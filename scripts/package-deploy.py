#!/usr/bin/env python3
"""Build and package both runtime images on an internet-connected Podman host."""
import argparse
import hashlib
import json
import re
import shutil
import subprocess
import tarfile
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PAYLOAD = (
    'LICENSE', 'db/init/01-roles.sql', 'scripts/backup.sh', 'scripts/credentials.py',
    'scripts/start-service.sh', 'scripts/start.sh',
    'db/upgrade/prepare.sql', 'db/upgrade/backup-role.sql', 'db/upgrade/rebind.sql',
)


def podman(*args, capture=False):
    return subprocess.run(['podman', *args], cwd=ROOT, check=True, text=True,
                          stdout=subprocess.PIPE if capture else None).stdout


def sha256(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def replace_once(text, old, new):
    if text.count(old) != 1:
        raise ValueError('Check deployment template: ' + old)
    return text.replace(old, new)


def runtime_secrets(compose):
    compose = re.sub(r'^      (?:[A-Z_]+_PASSWORD|PGPASSWORD):.*\n', '', compose, flags=re.M)
    def configure(match):
        service, body = match.groups()
        body = re.sub(r'^    entrypoint:.*\n', '', body, flags=re.M)
        if service == 'backup':
            body = body.replace('    environment:\n','    environment:\n      PGPASSFILE: /run/appl-private/config/pgpass\n',1)
        mounts = (f'      - ./.keys/{service}/private.pem:/run/appl-key.pem:ro,z\n'
                  f'      - ./.vault/{service}:/run/appl-vault:ro,z\n')
        scripts_mount = '      - ./scripts:/opt/appl-scripts:ro,z\n'
        if scripts_mount not in body:
            mounts += scripts_mount
        if '    volumes:\n' in body:
            body = body.replace('    volumes:\n','    volumes:\n'+mounts,1)
        else:
            body += '    volumes:\n'+mounts
        body += (f'    entrypoint: ["/bin/sh", "/opt/appl-scripts/start-service.sh", "{service}"]\n'
                 '    tmpfs:\n      - /run/appl-private:mode=1777\n')
        if '    pull_policy:' not in body: body += '    pull_policy: never\n'
        return f'  {service}:\n'+body
    return re.sub(r'^  (application|postgres|backup):\n((?:    [^\n]*\n|\n)+)',configure,compose,flags=re.M)


def export_image(package, image, platform, filename):
    info, = json.loads(podman('image', 'inspect', image, capture=True))
    actual = info['Os'] + '/' + info['Architecture']
    if actual != platform or image not in info['RepoTags']:
        raise ValueError(f'Expected {image} ({platform}), found {actual}')
    archive = package / 'archives' / filename
    podman('save', '--format', 'oci-archive', '--output', str(archive), image)
    if not archive.stat().st_size or podman('image', 'inspect', '--format', '{{.Id}}',
                                            image, capture=True).strip() != info['Id']:
        raise ValueError(f'Image changed during export: {image}')
    return f'{image}  {info["Id"]}  {actual}\n'


def package_images(output_dir, platform):
    arch = platform.split('/')[1]
    compose = (ROOT / 'compose.yaml').read_text()
    images = dict(re.findall(r'^  (application|postgres):\n    image: (\S+)$', compose, re.M))
    app = images['application'] + '-' + arch
    pg_version = images['postgres'].rsplit(':', 1)[1]
    postgres = f'localhost/applcontainer-postgres:{pg_version}-{arch}'
    version = images['application'].rsplit(':', 1)[1]
    name = f'applcontainer-{version}-linux-{arch}'
    build_block = '    build:\n      context: .\n      dockerfile: Containerfile\n'
    compose = replace_once(compose, build_block, '')
    for service, image in [('application', app), ('postgres', postgres)]:
        compose = replace_once(compose, f'  {service}:\n    image: {images[service]}\n',
                               f'  {service}:\n    image: {image}\n    platform: {platform}\n    pull_policy: never\n')
    compose = replace_once(compose, f'  backup:\n    image: {images["postgres"]}\n',
                           f'  backup:\n    image: {postgres}\n    platform: {platform}\n    pull_policy: never\n')
    compose = replace_once(compose, '${APP_BIND:-127.0.0.1}', '${APP_BIND:-0.0.0.0}')
    compose = replace_once(compose, '${ADMIN_PASSWORD:-admin}', '${ADMIN_PASSWORD:?Set ADMIN_PASSWORD in .env}')
    env = (ROOT / '.env.example').read_text()
    env = replace_once(env, 'APP_BIND=127.0.0.1', 'APP_BIND=0.0.0.0')
    env = re.sub(r'^# Local prototype\..*', '# Set passwords on the server before first startup.', env, count=1, flags=re.M)
    env = re.sub(r'^(\w+_PASSWORD)=.*$', '', env, flags=re.M)

    podman('build', '--platform', platform, '--format', 'oci', '-t', app, '-f', 'Containerfile', '.')
    manifest = json.loads(podman('manifest', 'inspect', images['postgres'], capture=True))
    digest, = [m['digest'] for m in manifest['manifests']
               if m['platform']['os'] == 'linux' and m['platform']['architecture'] == arch]
    source = images['postgres'].rsplit(':', 1)[0] + '@' + digest
    podman('pull', '--platform', platform, source)
    podman('tag', source, postgres)

    output_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.package-', dir=output_dir) as work:
        stage = Path(work)
        package = stage / 'applcontainer'
        (package / 'archives').mkdir(parents=True)
        for relative in PAYLOAD:
            src = ROOT / relative
            if src.is_symlink() or not src.is_file():
                raise ValueError(f'Expected regular file: {relative}')
            dst = package / relative
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(src, dst)
        (package / 'compose.yaml').write_text('name: applcontainer\n' + runtime_secrets(compose))
        (package/'docs').mkdir()
        for sample in ('example_sql.txt','example_data.txt'):
            shutil.copyfile(ROOT/'docs/examples'/sample, package/'docs'/sample)
        (package / 'README.txt').write_text((ROOT/'docs/deployment/README.txt').read_text())
        external = (ROOT/'compose.external.yaml').read_text().replace(images['application'],app)
        (package / 'compose.external.yaml').write_text(runtime_secrets(external))
        (package / '.env.example').write_text(env)
        record = export_image(package, app, platform, 'application.oci.tar')
        record += export_image(package, postgres, platform, 'postgres.oci.tar')
        (package / 'IMAGES.txt').write_text(record + f'PostgreSQL source: {source}\n')
        files = sorted(p for p in package.rglob('*') if p.is_file())
        (package / 'SHA256SUMS').write_text(''.join(
            f'{sha256(p)}  {p.relative_to(package).as_posix()}\n' for p in files))
        archive = stage / (name + '.tar')
        with tarfile.open(archive, 'w') as output:
            output.add(package, arcname=package.name)
        checksum = stage / (archive.name + '.sha256')
        checksum.write_text(f'{sha256(archive)}  {archive.name}\n')
        for path in (archive, checksum):
            print(path.replace(output_dir / path.name))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--platform', choices=['linux/amd64', 'linux/arm64'], default='linux/amd64')
    parser.add_argument('--output-dir', type=Path, default=ROOT / 'dist')
    args = parser.parse_args()
    try:
        package_images(args.output_dir.resolve(), args.platform)
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        parser.exit(1, f'Packaging failed: {error}\n')


if __name__ == '__main__':
    main()
