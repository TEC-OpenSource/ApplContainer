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
    'README.md', 'LICENSE', 'db/init/01-roles.sql',
    'docs/DEPLOYMENT.md', 'docs/USAGE.md', 'docs/ARCHITECTURE.md', 'docs/DEVELOPMENT.md',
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
        compose = replace_once(compose, f'    image: {images[service]}\n',
                               f'    image: {image}\n    platform: {platform}\n    pull_policy: never\n')
    compose = replace_once(compose, '${APP_BIND:-127.0.0.1}', '${APP_BIND:-0.0.0.0}')
    compose = replace_once(compose, '${ADMIN_PASSWORD:-admin}', '${ADMIN_PASSWORD:?Set ADMIN_PASSWORD in .env}')
    env = (ROOT / '.env.example').read_text()
    env = replace_once(env, 'APP_BIND=127.0.0.1', 'APP_BIND=0.0.0.0')
    env = re.sub(r'^# Local prototype\..*', '# Set passwords on the server before first startup.', env, count=1, flags=re.M)
    env = re.sub(r'^(\w+_PASSWORD)=.*$', r'\1=', env, flags=re.M)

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
        (package / 'compose.yaml').write_text('name: applcontainer\n' + compose)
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
