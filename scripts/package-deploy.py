#!/usr/bin/env python3
"""Build one self-contained offline archive per Linux architecture."""
import argparse
import copy
import hashlib
import json
import shutil
import subprocess
import tarfile
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

import yaml

from credentials import LOGINS

ROOT = Path(__file__).resolve().parent.parent
ENGINES = ('postgres', 'mysql')
ROLES = ('combined', 'database', 'application')
ARCHIVES = {'application': 'application.oci.tar', 'postgres': 'postgres.oci.tar', 'mysql': 'mysql.oci.tar'}


def podman(*args, capture=False):
    return subprocess.run(['podman', *args], cwd=ROOT, check=True, text=True,
                          stdout=subprocess.PIPE if capture else None).stdout


def sha256(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def source_compose(name):
    return yaml.safe_load((ROOT / name).read_text())


def profile(engine, role, images, platform):
    base = 'compose.mysql' if engine == 'mysql' else 'compose'
    suffix = {'application': '.external', 'database': '.database', 'combined': ''}[role]
    config = source_compose(base + suffix + '.yaml')
    for service, original in config['services'].items():
        body = original
        if 'extends' in original:
            parent = original['extends']
            body = copy.deepcopy(source_compose(parent['file'])['services'][parent['service']])
            body.update({k: v for k, v in original.items() if k != 'extends'})
            config['services'][service] = body
        body.pop('build', None)
        body['image'] = images[service]
        body['platform'] = platform
        body['pull_policy'] = 'never'
        env = body['environment']
        for key in list(env):
            if key.endswith('_PASSWORD') or (service == 'application' and key in LOGINS):
                del env[key]
        if service == 'application':
            body['ports'] = [s.replace('APP_BIND:-127.0.0.1', 'APP_BIND:-0.0.0.0') for s in body['ports']]
        body['entrypoint'] = ['/bin/sh', '/opt/appl-scripts/start-service.sh', service]
        mounts = body.setdefault('volumes', [])
        for mount in ('./scripts:/opt/appl-scripts:ro,z',
                      f'./.keys/{service}/private.pem:/run/appl-key.pem:ro,z',
                      f'./.vault/{service}:/run/appl-vault:ro,z'):
            if mount not in mounts:
                mounts.append(mount)
        tmpfs = body.setdefault('tmpfs', [])
        if '/run/appl-private:mode=1777' not in tmpfs:
            tmpfs.append('/run/appl-private:mode=1777')
    return config


def settings(engine, role):
    if role == 'combined':
        path = ROOT / ('.env.mysql.example' if engine == 'mysql' else '.env.example')
    else:
        path = ROOT / 'deploy' / role / '.env.example'
    lines = []
    for line in path.read_text().splitlines():
        key = line.partition('=')[0]
        if not line or line.startswith('#') or key.endswith('_PASSWORD') or key in LOGINS:
            continue
        if engine == 'mysql' and role != 'combined':
            if key in ('DB_HOST', 'DB_NAME', 'DB_SSLMODE', 'DB_SSL_ROOT_CERT') or (role == 'application' and key == 'DB_PORT'):
                continue
            if key == 'DB_PORT':
                line = 'DB_PORT=3306'
        lines.append(line.replace('APP_BIND=127.0.0.1', 'APP_BIND=0.0.0.0'))
    if engine == 'mysql' and role == 'application':
        lines.append('MYSQL_JDBC_URL=')
    return '\n'.join(lines) + '\n'


def database_image(source, arch, tag):
    index = json.loads(podman('manifest', 'inspect', source, capture=True))
    digest, = [m['digest'] for m in index['manifests']
               if m['platform']['os'] == 'linux' and m['platform']['architecture'] == arch]
    pinned = source.rsplit(':', 1)[0] + '@' + digest
    podman('pull', '--platform', 'linux/' + arch, pinned)
    podman('tag', pinned, tag)
    return pinned


def export_image(package, name, tag, platform):
    info, = json.loads(podman('image', 'inspect', tag, capture=True))
    if info['Os'] + '/' + info['Architecture'] != platform or tag not in info['RepoTags']:
        raise ValueError(f'Image platform or tag mismatch: {tag}')
    podman('save', '--format', 'oci-archive', '--output', str(package / 'archives' / ARCHIVES[name]), tag)
    if json.loads(podman('image', 'inspect', tag, capture=True))[0]['Id'] != info['Id']:
        raise ValueError(f'Image changed during export: {tag}')
    return f'{tag}  {info["Id"]}  {platform}\n'


def copy_files(package):
    for name in ('LICENSE', 'db.properties.example', 'db-names.properties.example', 'scripts/configure-db.py', 'scripts/select-install.py', 'scripts/start-service.sh', 'scripts/start.sh',
                 'scripts/credentials.py', 'scripts/WasDbProbe.java',
                 'db/init/01-roles.sql', 'db/mysql/01-bootstrap.sh', 'db/upgrade/prepare.sql',
                 'db/upgrade/prepare-mysql.sql', 'db/upgrade/rebind.sql'):
        dst = package / name
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / name, dst)
    shutil.copytree(ROOT / 'src/main/resources/db/migration', package / 'db/migration')
    shutil.copytree(ROOT / 'example', package / 'example', ignore=shutil.ignore_patterns('.*'))
    shutil.copytree(ROOT / 'docs/usage', package / 'docs/usage', ignore=shutil.ignore_patterns('.*'))
    guides = ROOT / 'docs/deployment'
    shutil.copyfile(guides / 'README.txt', package / 'README.txt')
    for name in ('DB-TABLES.md', 'DB-NAMING.md'):
        shutil.copyfile(guides / name, package / 'docs' / name)
    for src in guides.glob('*.txt'):
        if src.name != 'README.txt':
            shutil.copyfile(src, package / 'docs' / src.name)


def package_images(output_dir, platform):
    arch = platform.split('/')[1]
    version = ET.parse(ROOT / 'pom.xml').getroot().findtext('{*}version')
    app = 'localhost/applcontainer:' + version
    tags = {'application': app + '-' + arch}
    sources = {}
    for engine, file in [('postgres', 'compose.yaml'), ('mysql', 'compose.mysql.yaml')]:
        services = source_compose(file)['services']
        if services['application']['image'] != app:
            raise ValueError(f'Application version mismatch in {file}')
        source = services[engine]['image']
        tags[engine] = f"localhost/applcontainer-{engine}:{source.rsplit(':', 1)[1]}-{arch}"
        sources[engine] = database_image(source, arch, tags[engine])
    podman('build', '--platform', platform, '--format', 'oci', '-t', tags['application'], '-f', 'Containerfile', '.')
    output_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.package-', dir=output_dir) as work:
        stage = Path(work)
        package = stage / 'applcontainer'
        (package / 'archives').mkdir(parents=True)
        copy_files(package)
        for engine in ENGINES:
            for role in ROLES:
                directory = package / 'profiles' / engine / role
                directory.mkdir(parents=True)
                (directory / 'compose.yaml').write_text(yaml.safe_dump(profile(engine, role, tags, platform),
                                                                      sort_keys=False, width=180))
                (directory / '.env.example').write_text(settings(engine, role))
        record = ''.join(export_image(package, name, tag, platform) for name, tag in tags.items())
        (package / 'IMAGES.txt').write_text(record + ''.join(f'{k} source: {v}\n' for k, v in sources.items()))
        files = sorted(p for p in package.rglob('*') if p.is_file())
        (package / 'SHA256SUMS').write_text(''.join(f'{sha256(p)}  {p.relative_to(package)}\n' for p in files))
        archive = stage / f'applcontainer-{version}-linux-{arch}.tar'
        with tarfile.open(archive, 'w') as output:
            output.add(package, arcname='applcontainer')
        checksum = stage / (archive.name + '.sha256')
        checksum.write_text(f'{sha256(archive)}  {archive.name}\n')
        for path in (archive, checksum):
            print(path.replace(output_dir / path.name), flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--platform', choices=['linux/amd64', 'linux/arm64'])
    parser.add_argument('--output-dir', type=Path, default=ROOT / 'dist')
    args = parser.parse_args()
    for platform in ([args.platform] if args.platform else ('linux/amd64', 'linux/arm64')):
        package_images(args.output_dir.resolve(), platform)
