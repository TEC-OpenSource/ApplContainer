#!/usr/bin/env python3
"""Build one self-contained offline archive per Linux architecture."""
import argparse
import hashlib
import json
import shutil
import subprocess
import tarfile
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

import yaml

from credentials import IM_MOUNT, INSTALL_MODES, LOGINS

ROOT = Path(__file__).resolve().parent.parent
ENGINES = ('postgres', 'mysql')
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
    suffix = {'application': '.external', 'full': ''}[role]
    config = source_compose(base + suffix + '.yaml')
    if role == 'full':
        database = config['services'][engine]
        application = config['services']['application']
        if engine == 'postgres':
            port = '${DB_PORT:-5432}'
            database['environment']['PGPORT'] = port
            database['command'].extend(['-p', port])
            database['healthcheck']['test'].extend(['-p', port])
        else:
            port = '${DB_PORT:-3306}'
            database['command'].append('--port=' + port)
            database['healthcheck']['test'].insert(2, '--port=' + port)
            application['environment']['DB_URL'] = 'jdbc:mysql://mysql:' + port + '/?sslMode=REQUIRED'
        database['labels'] = {'dev.applcontainer.db-port': port}
    for service, body in config['services'].items():
        body.pop('build', None)
        body['image'] = images[service]
        body['platform'] = platform
        body['pull_policy'] = 'never'
        env = body['environment']
        for key in list(env):
            if key.endswith('_PASSWORD') or (service == 'application' and key in LOGINS):
                del env[key]
        if service == 'application':
            if role == 'full':
                env['DB_POOL_SIZE'] = '${DB_POOL_SIZE:-8}'
                env['DB_CONNECTION_TIMEOUT_MS'] = '${DB_CONNECTION_TIMEOUT_MS:-10000}'
            body['ports'] = [s.replace('APP_BIND:-127.0.0.1', 'APP_BIND:-0.0.0.0') for s in body['ports']]
        body['entrypoint'] = ['/bin/sh', '/opt/appl-scripts/start-service.sh', service]
        mounts = body.setdefault('volumes', [])
        mounts[:] = [mount for mount in mounts if ':/etc/appl-db:' not in mount]
        for mount in ('./scripts:/opt/appl-scripts:ro,z',
                      f'./.keys/{service}/private.pem:/run/appl-key.pem:ro,z',
                      f'./.vault/{service}:/run/appl-vault:ro,z'):
            if mount not in mounts:
                mounts.append(mount)
        if service == 'application':
            mounts.append(IM_MOUNT)
        tmpfs = body.setdefault('tmpfs', [])
        if '/run/appl-private:mode=1777' not in tmpfs:
            tmpfs.append('/run/appl-private:mode=1777')
    return config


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
    for name in ('LICENSE', 'db.properties.example', 'scripts/configure-db.py', 'scripts/select-install.py', 'scripts/start-service.sh', 'scripts/start.sh',
                 'scripts/relocate.sh', 'scripts/relocate.py',
                 'scripts/upgrade.sh', 'scripts/upgrade.py', 'scripts/stop.sh', 'scripts/reset.sh', 'scripts/compose.sh', 'scripts/full-service.py', 'scripts/credentials.py', 'scripts/WasDbProbe.java',
                 'db/init/01-roles.sql', 'db/mysql/01-bootstrap.sh', 'db/upgrade/rebind.sql'):
        dst = package / name
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / name, dst)
        if name.startswith('scripts/') and dst.suffix == '.sh':
            dst.chmod(0o755)
    shutil.copyfile(ROOT / 'deploy/application/env.properties.example', package / 'env.properties.example')
    shutil.copytree(ROOT / 'src/main/resources/db/migration', package / 'db/migration')
    shutil.copytree(ROOT / 'example', package / 'example', ignore=shutil.ignore_patterns('.*'))
    docs = ROOT / 'docs/guide'
    shutil.copyfile(docs / 'installation/README.txt', package / 'README.txt')
    for section in ('installation', 'database', 'operations', 'migration', 'usage', 'example'):
        destination = package / 'docs/guide' / section
        destination.mkdir(parents=True)
        for src in (docs / section).iterdir():
            if src.suffix in ('.txt', '.md') and src.name not in ('README.txt', 'MYSQL.md'):
                shutil.copyfile(src, destination / src.name)


def prepare_installation(package, tags, platform):
    copy_files(package)
    for engine in ENGINES:
        directory = package / 'compose' / engine
        directory.mkdir(parents=True)
        for role in INSTALL_MODES:
            config = profile(engine, role, tags, platform)
            (directory / (role + '.yaml')).write_text(yaml.safe_dump(config, sort_keys=False, width=180))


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
        prepare_installation(package, tags, platform)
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
