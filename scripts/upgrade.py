#!/usr/bin/env python3
"""Replace just the WAS of an installed offline package. No Compose down or DB changes."""
import fcntl
import hashlib
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path

ARCHIVE = 'archives/application.oci.tar'
TAG = re.compile(r'localhost/applcontainer:([0-9]+\.[0-9]+\.[0-9]+)-(amd64|arm64)')
ENTRYPOINT = ['/bin/sh', '/opt/appl-scripts/start-service.sh', 'application']


def podman(*args, timeout=60):
    # Do not echo environment variables or a full container command on failure.
    try:
        result = subprocess.run(['podman', *args], text=True, capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise ValueError(f'podman {args[0]} 시간 초과') from None
    if result.returncode:
        raise ValueError(f'podman {args[0]} 실패 (종료 코드 {result.returncode})')
    return result.stdout.strip()


def digest(path):
    value = hashlib.sha256()
    with path.open('rb') as stream:
        for data in iter(lambda: stream.read(1024 * 1024), b''):
            value.update(data)
    return value.hexdigest()


def checksums(root):
    result = {}
    for line in (root / 'SHA256SUMS').read_text().splitlines():
        checksum, name = line.split('  ', 1)
        if name in result or not re.fullmatch('[0-9a-f]{64}', checksum):
            raise ValueError('SHA256SUMS 형식을 확인하세요.')
        result[name] = checksum
    return result


def verify(root, sums, name):
    path = root / name
    if path.is_symlink() or not path.is_file() or digest(path) != sums.get(name):
        raise ValueError(f'파일 무결성 검사 실패: {name}')


def application(root, sums):
    verify(root, sums, 'IMAGES.txt')
    lines = (root / 'IMAGES.txt').read_text().splitlines()
    line, = [s for s in lines if s.startswith('localhost/applcontainer:')]
    tag, image_id, platform = line.split()
    image_id = image_id.replace('sha256:', '', 1)
    match = TAG.fullmatch(tag)
    if not match or not re.fullmatch('[0-9a-f]{64}', image_id) or platform != 'linux/' + match[2]:
        raise ValueError('IMAGES.txt의 WAS 이미지, 버전과 CPU를 확인하세요.')
    return tag, image_id, platform, line


def version(tag):
    return tuple(map(int, TAG.fullmatch(tag)[1].split('.')))


def compatible(root, package, installed, incoming, engine):
    directory = 'db/migration/' + ('postgresql' if engine == 'postgres' else 'mysql') + '/'
    sql = {k: v for k, v in installed.items() if k.startswith(directory)}
    if not sql or sql != {k: v for k, v in incoming.items() if k.startswith(directory)}:
        raise ValueError('DB 설치 SQL이 달라 WAS만 교체할 수 없습니다. DB 변경 절차를 확인하세요.')
    for name in ('scripts/start-service.sh', *sql):
        if installed[name] != incoming.get(name):
            raise ValueError('컨테이너 기동 방식이 다릅니다. 해당 버전의 설치 안내를 확인하세요.')
        verify(root, installed, name)
        verify(package, incoming, name)


def inspect(*ids):
    return json.loads(podman('container', 'inspect', *ids))


def active_was(root, mode, engine):
    ids = podman('ps', '-aq', '--filter', 'label=com.docker.compose.service=application').split()
    apps = []
    candidates = inspect(*ids) if ids else []
    for item in candidates:
        mounts = {m['Destination']: Path(m['Source']).resolve() for m in item['Mounts'] if m.get('Source')}
        if mounts.get('/run/appl-vault') != root / '.vault/application':
            continue
        if (mounts.get('/run/appl-key.pem') != root / '.keys/application/private.pem'
                or mounts.get('/opt/appl-scripts') != root / 'scripts'):
            raise ValueError('WAS의 설정 경로와 설치 디렉터리가 다릅니다.')
        apps.append(item)
    if len(apps) != 1 or not apps[0]['State']['Running']:
        raise ValueError('이 설치 경로에 실행 중인 WAS 한 개가 필요합니다. 먼저 start.sh로 기동하세요.')
    app = apps[0]
    labels = app['Config']['Labels']
    project = labels.get('io.podman.compose.project') or labels.get('com.docker.compose.project')
    if not project or os.environ.get('COMPOSE_PROJECT_NAME', project) != project:
        raise ValueError('설치 시 사용한 COMPOSE_PROJECT_NAME을 확인하세요.')
    if mode == 'full':
        db = podman('ps', '-q', '--no-trunc', '--filter', 'label=com.docker.compose.project=' + project,
                    '--filter', 'label=com.docker.compose.service=' + engine).split()
        if len(db) != 1 or db[0] not in app.get('Dependencies', []):
            raise ValueError('기존 FULL DB 컨테이너와 WAS의 연결을 확인하세요.')
    return app


def creation_args(app, old, new):
    # Only replay the packaged Podman Compose arguments, never a command string via a shell.
    args = list(app['Config'].get('CreateCommand') or [])
    if (len(args) < 4 or Path(args[0]).name != 'podman' or args[1] not in ('create', 'run')
            or args[-1] != old or app['Config']['Entrypoint'] != ENTRYPOINT
            or any(arg.partition('=')[0] in ('--replace', '--rm', '--privileged', '--cidfile') for arg in args)
            or args.count('--name=' + app['Name'].lstrip('/')) != 1):
        raise ValueError('지원하는 Podman Compose WAS 생성 설정을 확인할 수 없습니다.')
    args = [arg for arg in args[2:-1] if arg not in ('-d', '--detach')]
    return ['create', *args, new]


def healthy(cid):
    for path in ('health', 'health/readiness'):
        health = json.loads(podman('exec', cid, 'curl', '-fsS', '--max-time', '5',
                                   'http://127.0.0.1:8080/actuator/' + path, timeout=10))
        if health.get('status') != 'UP':
            return False
    return podman('exec', cid, 'curl', '-fsS', '--max-time', '5', '-o', '/dev/null', '-w',
                  '%{http_code}', 'http://127.0.0.1:8080/login', timeout=10) == '200'


def wait_ready(cid, restoring=False):
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        item, = inspect(cid)
        if (not item['State']['Running'] or item['State'].get('Restarting')
                or (not restoring and item.get('RestartCount', 0))):
            break
        try:
            if healthy(cid):
                return
        except ValueError:
            pass
        time.sleep(2)
    raise ValueError('WAS 기동 확인 실패: ' + cid[:12])


def replace_tag(text, old, new):
    pattern = r'(?m)^([ \t]+image:[ \t]+)' + re.escape(old) + r'([ \t]*)$'
    result, count = re.subn(pattern, lambda m: m[1] + new + m[2], text)
    if count != 1:
        raise ValueError('Compose 파일에서 기존 WAS 이미지 한 개를 확인할 수 없습니다.')
    return result


def stage_files(root, package, stage, installed, incoming, old, new):
    staged = stage / 'next'
    changes = {'IMAGES.txt': (root / 'IMAGES.txt').read_text().replace(old[3], new[3])}
    for name in ['compose.yaml', *[n for n in installed if re.fullmatch(
            r'compose/(postgres|mysql)/(application|full)\.yaml', n)]]:
        changes[name] = replace_tag((root / name).read_text(), old[0], new[0])
    archive = staged / ARCHIVE
    archive.parent.mkdir(parents=True)
    shutil.copyfile(package / ARCHIVE, archive)
    verify(staged, incoming, ARCHIVE)
    sums = installed.copy()
    sums[ARCHIVE] = incoming[ARCHIVE]
    for name, content in changes.items():
        path = staged / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)
        if name in sums:
            sums[name] = digest(path)
    (staged / 'SHA256SUMS').write_text(''.join(f'{value}  {key}\n' for key, value in sums.items()))
    names = [ARCHIVE, *changes, 'SHA256SUMS']
    for name in names:
        path = root / name
        if path.is_symlink() or root not in path.resolve().parents:
            raise ValueError('설치 파일 경로를 확인하세요: ' + name)
        if path.exists():
            saved = stage / 'previous' / name
            saved.parent.mkdir(parents=True, exist_ok=True)
            os.link(path, saved)
            shutil.copymode(path, staged / name)
    return names


def rollback(root, stage, previous, name, candidate, changed):
    for filename in reversed(changed):
        saved = stage / 'previous' / filename
        if saved.exists():
            os.replace(saved, root / filename)
        else:
            (root / filename).unlink(missing_ok=True)
    if candidate:
        podman('rm', '-f', candidate)
    original, = inspect(previous)
    if original['Name'].lstrip('/') != name:
        podman('rename', previous, name)
    if not original['State']['Running']:
        podman('start', previous)
    wait_ready(previous, restoring=True)


def upgrade(root, package):
    mode = (root / 'deployment-target').read_text().strip()
    engine = (root / 'deployment-engine').read_text().strip()
    if mode not in ('full', 'application') or engine not in ('postgres', 'mysql') or root == package:
        raise ValueError('기존 설치 경로와 별도로 압축을 푼 새 배포본 경로를 확인하세요.')
    groups = ['application', engine] if mode == 'full' else ['application']
    if (root / '.vault/ready').read_text().splitlines() != groups:
        raise ValueError('설치 방식과 저장된 DB 설정이 일치하지 않습니다.')
    installed, incoming = checksums(root), checksums(package)
    old, new = application(root, installed), application(package, incoming)
    if old[2] != new[2]:
        raise ValueError('기존 WAS와 새 배포본의 CPU가 다릅니다.')
    app = active_was(root, mode, engine)
    if app['Image'].replace('sha256:', '', 1) != old[1]:
        raise ValueError('실행 중인 WAS와 설치 기록의 이미지 ID가 다릅니다.')
    if old[:2] == new[:2]:
        print('이미 같은 WAS 이미지가 설치되어 있습니다.')
        return
    if version(new[0]) <= version(old[0]):
        raise ValueError('기존 WAS보다 높은 버전의 배포본을 지정하세요.')
    print(f'{mode.upper()} / {engine}  {old[0]} -> {new[0]}', flush=True)
    compatible(root, package, installed, incoming, engine)
    command = creation_args(app, old[0], new[0])
    previous, name = app['Id'], app['Name'].lstrip('/')
    if not healthy(previous):
        raise ValueError('기존 WAS 상태를 먼저 확인하세요.')
    stage = root / '.was-upgrade'
    if stage.exists():
        raise ValueError('이전 작업 파일이 남아 있습니다. .was-upgrade와 컨테이너 상태를 확인하세요.')
    stage.mkdir(mode=0o700)
    cleanup = True
    try:
        names = stage_files(root, package, stage, installed, incoming, old, new)
        exists = subprocess.run(['podman', 'image', 'exists', new[0]]).returncode
        if exists == 1:
            podman('load', '-i', str(stage / 'next' / ARCHIVE), timeout=600)
        elif exists != 0:
            raise ValueError('Podman의 WAS 이미지 상태를 확인할 수 없습니다.')
        actual = podman('image', 'inspect', '--format', '{{.Id}} {{.Os}}/{{.Architecture}}', new[0])
        if actual.replace('sha256:', '', 1) != new[1] + ' ' + new[2]:
            raise ValueError('새 WAS 이미지 ID 또는 CPU가 배포 기록과 다릅니다.')
        candidate = None
        changed = []
        try:
            print('기존 WAS를 중지하고 새 WAS를 기동합니다.', flush=True)
            podman('stop', previous)
            podman('rename', previous, name + '-previous-' + previous[:12])
            candidate = podman(*command)
            item, = inspect(candidate)
            if item['Image'].replace('sha256:', '', 1) != new[1]:
                raise ValueError('생성된 WAS 이미지 ID가 다릅니다.')
            podman('start', candidate)
            wait_ready(candidate)
            for filename in names:
                changed.append(filename)
                os.replace(stage / 'next' / filename, root / filename)
        except (Exception, KeyboardInterrupt) as failure:
            print('업그레이드 실패. 기존 WAS를 복구합니다.', file=sys.stderr, flush=True)
            cleanup = False
            try:
                rollback(root, stage, previous, name, candidate, changed)
            except (Exception, KeyboardInterrupt) as recovery:
                raise ValueError(f'자동 복구 실패. 기존 WAS {previous[:12]}와 {stage}를 유지합니다. {recovery}') from None
            cleanup = True
            raise ValueError(f'{failure} 기존 WAS 복구와 상태 확인을 완료했습니다.') from None
        podman('rm', previous)
        print('WAS 업그레이드 완료: ' + new[0], flush=True)
    finally:
        if cleanup:
            shutil.rmtree(stage)


def interrupt(signum, frame):
    raise KeyboardInterrupt()


if __name__ == '__main__':
    os.umask(0o077)
    signal.signal(signal.SIGTERM, interrupt)
    try:
        root, package = (Path(p).resolve(strict=True) for p in sys.argv[1:])
        if not (root / '.vault/ready').is_file():
            raise ValueError('기존 설치 디렉터리에서 실행하세요.')
        with (root / '.install.lock').open('a') as install, (root / '.vault/.lock').open('a') as vault:
            for lock in (install, vault):
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            upgrade(root, package)
    except BlockingIOError:
        sys.exit('다른 설치 또는 설정 작업이 진행 중입니다.')
    except (OSError, ValueError) as error:
        sys.exit(str(error))
