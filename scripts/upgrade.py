#!/usr/bin/env python3
"""Upgrade the WAS and its host tools without restarting the DB."""
import argparse
import fcntl
import hashlib
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tarfile
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path

from credentials import (EXCEL_LIMIT_ENTRY, IM_KEY, IM_TARGET, env_path, prepare_im_key,
                         read_settings, with_was_settings)

ARCHIVE = 'archives/application.oci.tar'
REGISTRY_GRANT = 'db/migration/postgresql/V15__drop_registration.sql'
REGISTRY_GRANT_SQL = b'GRANT DELETE ON "${policies}".table_registry TO ddl_user;\n'
RELEASE = r'([0-9]+\.[0-9]+\.[0-9]+)'
TAG = re.compile(r'localhost/applcontainer:' + RELEASE + r'-(amd64|arm64)')
DOWNLOAD = re.compile(r'applcontainer-' + RELEASE + r'-linux-(amd64|arm64)\.tar')
ENTRYPOINT = ['/bin/sh', '/opt/appl-scripts/start-service.sh', 'application']
# start-service.sh is shared with the DB container and checked by compatible().
HOST_TOOLS = (
    'scripts/start.sh', 'scripts/stop.sh', 'scripts/reset.sh', 'scripts/compose.sh',
    'scripts/relocate.sh', 'scripts/relocate.py',
    'scripts/full-service.py', 'scripts/credentials.py', 'scripts/WasDbProbe.java',
    'scripts/configure-db.py', 'scripts/select-install.py', 'scripts/upgrade.sh', 'scripts/upgrade.py',
)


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
    if path.resolve() != path or not path.is_file() or digest(path) != sums.get(name):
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


def check_was_image(root, expected, app):
    tags = re.findall(r'(?m)^[ \t]+image:[ \t]+(localhost/applcontainer:[^\s]+)[ \t]*$',
                      (root / 'compose.yaml').read_text())
    if tags != [expected[0]]:
        raise ValueError(f'WAS 버전 불일치: IMAGES.txt={expected[0]}, compose.yaml={", ".join(tags) or "확인 불가"}. '
                         '기존 설치 폴더에 새 tar를 덮어썼는지 확인하세요. 설치 파일을 복구한 뒤 업그레이드하세요.')
    if not app:
        return
    actual = app.get('Image', '').replace('sha256:', '', 1)
    if actual != expected[1] or app.get('ImageName', expected[0]) != expected[0]:
        raise ValueError(f'WAS 이미지 불일치: 설치 기록={expected[0]} ({expected[1][:12]}), '
                         f'컨테이너={app.get("ImageName", "확인 불가")} ({actual[:12]}). '
                         '기존 컨테이너를 삭제하지 말고 설치 폴더와 업그레이드 기록을 확인하세요.')


def compatible(root, package, installed, incoming, engine):
    directory = 'db/migration/' + ('postgresql' if engine == 'postgres' else 'mysql') + '/'
    sql = {k: v for k, v in installed.items() if k.startswith(directory)}
    expected = {k: v for k, v in incoming.items() if k.startswith(directory)}
    additions = []
    # FULL runs this additive grant via Flyway. Application leaves grants to the DBA.
    if engine == 'postgres' and REGISTRY_GRANT not in sql and REGISTRY_GRANT in expected:
        verify(package, incoming, REGISTRY_GRANT)
        if (package / REGISTRY_GRANT).read_bytes() == REGISTRY_GRANT_SQL:
            if (root / REGISTRY_GRANT).exists() or (root / REGISTRY_GRANT).is_symlink():
                raise ValueError('기존 DB 설치 파일을 확인하세요: ' + REGISTRY_GRANT)
            expected.pop(REGISTRY_GRANT)
            additions.append(REGISTRY_GRANT)
    if not sql or sql != expected:
        raise ValueError('DB 설치 SQL이 달라 WAS만 교체할 수 없습니다. DB 변경 절차를 확인하세요.')
    for name in ('scripts/start-service.sh', *sql):
        if name not in installed or installed[name] != incoming.get(name):
            raise ValueError('컨테이너 기동 방식이 다릅니다. 해당 버전의 설치 안내를 확인하세요.')
        verify(root, installed, name)
        verify(package, incoming, name)
    return additions


def tool_changes(root, package, installed, incoming):
    changes = []
    for name in HOST_TOOLS:
        verify(package, incoming, name)
        path = root / name
        if path.resolve() != path or (path.exists() and not path.is_file()):
            raise ValueError('운영 스크립트 경로를 확인하세요: ' + name)
        actual = digest(path) if path.exists() else None
        # v1.5 operators may have already copied the new files by hand.
        if actual and actual not in (installed.get(name), incoming[name]):
            raise ValueError('직접 수정한 운영 파일입니다. 변경 내용을 먼저 확인하세요: ' + name)
        needs_execute = path.suffix == '.sh' and actual and not (path.stat().st_mode & 0o100)
        if actual != incoming[name] or installed.get(name) != incoming[name] or needs_execute:
            changes.append(name)
    return changes


def stage_tools(package, staged, incoming, tools):
    for name in tools:
        path = staged / name
        path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(package / name, path)
        verify(staged, incoming, name)
        path.chmod(0o755 if path.suffix == '.sh' else 0o644)
        if path.suffix == '.py':
            try:
                compile(path.read_bytes(), name, 'exec')
            except (SyntaxError, ValueError):
                raise ValueError('Python 구문을 확인하세요: ' + name) from None
        elif path.suffix == '.sh':
            if subprocess.run(['sh', '-n', path], capture_output=True).returncode:
                raise ValueError('셸 구문을 확인하세요: ' + name)


def inspect(*ids):
    return json.loads(podman('container', 'inspect', *ids))


def find_installation():
    """Resolve a single installed project from its WAS, including stopped containers."""
    project = os.environ.get('COMPOSE_PROJECT_NAME')
    ids = podman('ps', '-aq', '--filter', 'label=com.docker.compose.service=application').split()
    candidates = []
    for item in inspect(*ids) if ids else []:
        labels = item['Config'].get('Labels') or {}
        name = labels.get('com.docker.compose.project', '')
        if not TAG.fullmatch(item.get('ImageName', '')) or (project and name != project):
            continue
        directory = Path(labels.get('com.docker.compose.project.working_dir') or '')
        if (not re.fullmatch('[a-zA-Z0-9][a-zA-Z0-9_.-]*', name)
                or labels.get('io.podman.compose.project', name) != name
                or not directory.is_absolute() or directory == Path('/') or directory.resolve() != directory):
            raise ValueError('기존 WAS의 프로젝트와 설치 경로를 확인하세요.')
        mounts = {m['Destination']: m.get('Source') for m in item.get('Mounts', [])}
        for target, relative in (('/opt/appl-scripts', 'scripts'), ('/run/appl-vault', '.vault/application'),
                                 ('/run/appl-key.pem', '.keys/application/private.pem')):
            if mounts.get(target) != str(directory / relative):
                raise ValueError('기존 WAS의 설치 경로와 마운트가 다릅니다: ' + name)
        candidates.append((name, directory))
    if not candidates:
        raise ValueError('기존 WAS를 찾지 못했습니다. 설치 계정과 podman ps -a를 확인하세요. '
                         '처음 설치할 때는 README.txt의 설치 방식 선택부터 진행하세요.')
    if len(candidates) != 1:
        names = ', '.join(name for name, _ in candidates)
        raise ValueError(f'기존 WAS가 여러 개입니다: {names}. COMPOSE_PROJECT_NAME으로 선택하세요.')
    name, root = candidates[0]
    for path in ('deployment-target', 'deployment-engine', 'db.properties', '.vault/application/secrets.cms',
                 '.keys/application/private.pem'):
        if not (root / path).is_file() or (root / path).resolve() != root / path:
            raise ValueError(f'기존 설치 파일이 없습니다: {root / path}. 폴더를 삭제했다면 신규 설치가 필요합니다. '
                             '컨테이너와 DB는 변경하지 않았습니다. README.txt를 확인하세요.')
    return root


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
        if not apps:
            raise ValueError(f'{root}에 연결된 WAS가 없습니다. 설치 폴더를 옮겼다면 새 경로에서 '
                             'relocate.sh --check로 먼저 확인하세요. 기존 설치와 같은 Podman 계정을 사용하세요.')
        if len(apps) > 1:
            raise ValueError('같은 설치 경로에 WAS가 여러 개 있습니다. podman ps -a로 확인하세요.')
        raise ValueError('기존 WAS가 중지돼 있습니다. 먼저 기존 설치 폴더에서 ./scripts/start.sh로 기동하세요.')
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


def application_entrypoint(value):
    # Podman 4.4 joins the arguments with spaces. Never execute or parse that string.
    return value == ENTRYPOINT or value == ' '.join(ENTRYPOINT)


def creation_args(app, old, new, root=None, compose=''):
    # Only replay the packaged Podman Compose arguments, never a command string via a shell.
    args = list(app['Config'].get('CreateCommand') or [])
    if not application_entrypoint(app['Config'].get('Entrypoint')):
        raise ValueError('WAS 시작 명령(Config.Entrypoint)이 배포본과 달라 업그레이드를 중단합니다.')
    if (len(args) < 4 or Path(args[0]).name != 'podman' or args[1] not in ('create', 'run')
            or args[-1] != old
            or any(arg.partition('=')[0] in ('--replace', '--rm', '--privileged', '--cidfile') for arg in args)
            or args.count('--name=' + app['Name'].lstrip('/')) != 1):
        raise ValueError('지원하는 Podman Compose WAS 생성 설정을 확인할 수 없습니다.')
    args = [arg for arg in args[2:-1] if arg not in ('-d', '--detach')]
    if (root and EXCEL_LIMIT_ENTRY in compose and env_path(root).is_file()
            and not any(v.startswith('EXCEL_UNCOMPRESSED_LIMIT=') for v in app['Config'].get('Env', []))):
        limit = read_settings({'EXCEL_UNCOMPRESSED_LIMIT'}, root).get('EXCEL_UNCOMPRESSED_LIMIT')
        if limit:
            args.extend(['-e', 'EXCEL_UNCOMPRESSED_LIMIT=' + limit])
    if root and f'./{IM_KEY}:{IM_TARGET}:' in compose:
        mounted = [m for m in app.get('Mounts', []) if m['Destination'] == IM_TARGET]
        if not mounted:
            args.extend(['-v', f'{root / IM_KEY}:{IM_TARGET}:ro,z'])
        elif mounted[0].get('Source') != str(root / IM_KEY) or mounted[0].get('RW'):
            raise ValueError('기존 WAS의 IM_SETTINGS_KEY 마운트와 compose.yaml을 확인하세요.')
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


def stage_files(root, package, stage, installed, incoming, old, new, tools):
    staged = stage / 'next'
    names = list(tools)
    sums = installed.copy()
    sums.update({name: incoming[name] for name in tools})
    changes = {}
    if old[:2] != new[:2]:
        changes['IMAGES.txt'] = (root / 'IMAGES.txt').read_text().replace(old[3], new[3])
        for name in ['compose.yaml', *[n for n in installed if re.fullmatch(
                r'compose/(postgres|mysql)/(application|full)\.yaml', n)]]:
            changes[name] = with_was_settings(replace_tag((root / name).read_text(), old[0], new[0]))
        archive = staged / ARCHIVE
        archive.parent.mkdir(parents=True)
        shutil.copyfile(package / ARCHIVE, archive)
        verify(staged, incoming, ARCHIVE)
        sums[ARCHIVE] = incoming[ARCHIVE]
        names.append(ARCHIVE)
    stage_tools(package, staged, incoming, tools)
    for name, content in changes.items():
        path = staged / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)
        if name in sums:
            sums[name] = digest(path)
    (staged / 'SHA256SUMS').write_text(''.join(f'{value}  {key}\n' for key, value in sums.items()))
    names.extend([*changes, 'SHA256SUMS'])
    for name in names:
        path = root / name
        if path.is_symlink() or root not in path.resolve().parents:
            raise ValueError('설치 파일 경로를 확인하세요: ' + name)
        if path.exists():
            saved = stage / 'previous' / name
            saved.parent.mkdir(parents=True, exist_ok=True)
            os.link(path, saved)
            shutil.copymode(path, staged / name)
            if name in HOST_TOOLS and path.suffix == '.sh':
                (staged / name).chmod((path.stat().st_mode & 0o777) | 0o100)
    return names


def restore_files(root, stage, changed):
    for filename in reversed(changed):
        saved = stage / 'previous' / filename
        if saved.exists():
            os.replace(saved, root / filename)
        else:
            (root / filename).unlink(missing_ok=True)


def rollback(root, stage, previous, name, candidate, changed):
    # A timeout while removing the previous container can leave only the new WAS.
    # Confirm the original still exists before reverting files or removing the candidate.
    original, = inspect(previous)
    restore_files(root, stage, changed)
    if candidate:
        podman('rm', '-f', candidate)
    if original['Name'].lstrip('/') != name:
        podman('rename', previous, name)
    if not original['State']['Running']:
        podman('start', previous)
    wait_ready(previous, restoring=True)


def prepare_image(stage, new):
    exists = subprocess.run(['podman', 'image', 'exists', new[0]]).returncode
    if exists == 1:
        podman('load', '-i', str(stage / 'next' / ARCHIVE), timeout=600)
    elif exists != 0:
        raise ValueError('Podman의 WAS 이미지 상태를 확인할 수 없습니다.')
    actual = podman('image', 'inspect', '--format', '{{.Id}} {{.Os}}/{{.Architecture}}', new[0])
    if actual.replace('sha256:', '', 1) != new[1] + ' ' + new[2]:
        raise ValueError('새 WAS 이미지 ID 또는 CPU가 배포 기록과 다릅니다.')


def upgrade(root, package, check=False):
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
    check_was_image(root, old, app)
    replace_was = old[:2] != new[:2]
    if replace_was and version(new[0]) <= version(old[0]):
        raise ValueError('기존 WAS보다 높은 버전의 배포본을 지정하세요.')
    stage = root / '.was-upgrade'
    if stage.exists() or stage.is_symlink():
        raise ValueError('이전 작업 파일이 남아 있습니다. .was-upgrade와 컨테이너 상태를 확인하세요.')
    additions = compatible(root, package, installed, incoming, engine)
    tools = tool_changes(root, package, installed, incoming) + additions
    previous, name = app['Id'], app['Name'].lstrip('/')
    if not healthy(previous):
        raise ValueError('기존 WAS 상태를 먼저 확인하세요.')
    if not replace_was and not tools:
        # The previous upgrade script may have left its input tar in APP_HOME.
        verify(root, installed, ARCHIVE)
        verify(package, incoming, ARCHIVE)
        if installed[ARCHIVE] != incoming[ARCHIVE]:
            raise ValueError('같은 버전의 WAS 이미지 파일이 설치본과 다릅니다. 배포 파일을 확인하세요.')
        print('이미 같은 WAS 이미지와 운영 스크립트가 설치되어 있습니다. DB와 설치 파일은 변경하지 않습니다.')
        return
    print(f'{mode.upper()} / {engine}  {old[0]} -> {new[0]}', flush=True)
    if tools:
        print('운영 파일 갱신 대상: ' + ', '.join(tools), flush=True)
    compose = with_was_settings((root / 'compose.yaml').read_text())
    prepare_im_key(root, compose, check=True)
    if replace_was:
        command = creation_args(app, old[0], new[0], root, compose)
    if check:
        if replace_was:
            verify(package, incoming, ARCHIVE)
            replace_tag(compose, old[0], new[0])
        print('업그레이드 사전 점검 완료. 기존 WAS와 설치 파일을 변경하지 않았습니다.')
        return
    stage.mkdir(mode=0o700)
    cleanup = True
    try:
        names = stage_files(root, package, stage, installed, incoming, old, new, tools)
        if replace_was:
            prepare_image(stage, new)
            prepare_im_key(root, compose)
        candidate = None
        changed = []
        try:
            if replace_was:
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
            for filename in tools:
                verify(root, incoming, filename)
            if not healthy(candidate or previous):
                raise ValueError('운영 파일 반영 후 WAS 상태 확인에 실패했습니다.')
            if replace_was:
                podman('rm', previous)
        except (Exception, KeyboardInterrupt) as failure:
            print('업그레이드 실패. 이전 상태를 복구합니다.', file=sys.stderr, flush=True)
            cleanup = False
            try:
                if replace_was:
                    rollback(root, stage, previous, name, candidate, changed)
                else:
                    restore_files(root, stage, changed)
            except (Exception, KeyboardInterrupt) as recovery:
                raise ValueError(f'자동 복구 실패. 기존 WAS {previous[:12]}와 {stage}를 확인하세요. {recovery}') from None
            cleanup = True
            message = '기존 운영 파일을 복구했습니다.'
            if replace_was:
                message += ' 기존 WAS 복구와 상태 확인을 완료했습니다.'
            raise ValueError(f'{failure} {message}') from None
        print('업그레이드 완료: ' + new[0], flush=True)
    finally:
        if cleanup:
            shutil.rmtree(stage)


def interrupt(signum, frame):
    raise KeyboardInterrupt()


def download_tag(path):
    match = DOWNLOAD.fullmatch(path.name)
    if match:
        return f'localhost/applcontainer:{match[1]}-{match[2]}'


def latest_package(home):
    installed = application(home, checksums(home))[0]
    cpu = TAG.fullmatch(installed)[2]
    candidates = {}
    for path in (home / 'upgrade/applcontainer', home / 'upgrade', home / 'applcontainer'):
        if (path / 'IMAGES.txt').is_file():
            if path.resolve() != path:
                raise ValueError('새 배포본은 심볼릭 링크가 아닌 실제 경로에 두세요.')
            candidates[path] = application(path, checksums(path))[0]
    for folder in (home / 'upgrade', home):
        for path in folder.glob('applcontainer-*-linux-*.tar'):
            tag = download_tag(path)
            if tag:
                candidates[path] = tag

    # Rank before checking the tar. A broken newest release must not select an older one.
    versions = {path: version(tag) for path, tag in candidates.items() if TAG.fullmatch(tag)[2] == cpu}
    if not versions:
        raise ValueError(f'{home} 또는 upgrade 폴더에서 {cpu} 배포본을 찾지 못했습니다. '
                         f'applcontainer-X.Y.Z-linux-{cpu}.tar와 .sha256 또는 압축을 푼 폴더가 필요합니다. 발견: 0개')
    latest = max(versions.values())
    matches = [path for path, number in versions.items() if number == latest]
    if len(matches) != 1:
        number = '.'.join(map(str, latest))
        raise ValueError(f'{cpu} 최신 버전 {number}의 배포본이 {len(matches)}개입니다. '
                         '사용할 tar 또는 폴더 경로를 ./scripts/upgrade.sh 뒤에 지정하세요.')
    return matches[0]


def directories(home, current, other):
    installed = (home / 'deployment-target').is_file()
    if other:
        path = Path(other).expanduser()
        if installed and path.is_symlink():
            raise ValueError('새 배포본은 심볼릭 링크가 아닌 실제 경로에 두세요.')
        path = path.resolve(strict=True)
    elif not installed:
        path = current if (current / 'deployment-target').is_file() else find_installation()
    else:
        path = latest_package(home)
        if path.resolve() != path:
            raise ValueError('새 배포본은 심볼릭 링크가 아닌 실제 경로에 두세요.')
    root, package = (home, path) if installed else (path, home)
    if root == package or (package / 'deployment-target').exists():
        raise ValueError('새 tar를 기존 설치 폴더와 별도의 빈 폴더에 풀고 새 스크립트를 실행하세요.')
    return root, package


@contextmanager
def unpack(package):
    if package.is_dir():
        yield package
        return
    checksum = package.with_name(package.name + '.sha256')
    if (package.is_symlink() or not package.is_file() or checksum.is_symlink() or not checksum.is_file()
            or checksum.read_text().split() != [digest(package), package.name]):
        raise ValueError('배포 파일과 .sha256 파일의 이름 및 체크섬을 확인하세요.')
    # Do not extract links, devices, absolute paths or traversal entries, even on Python 3.9.
    with tempfile.TemporaryDirectory(dir=package.parent, prefix='.incoming-') as tmp:
        directory = Path(tmp) / 'applcontainer'
        with tarfile.open(package, 'r:') as archive:
            for entry in archive:
                name = Path(entry.name)
                if (not name.parts or name.parts[0] != 'applcontainer' or '..' in name.parts
                        or not (entry.isfile() or entry.isdir())):
                    raise ValueError('배포 파일에 허용되지 않은 경로 또는 형식이 있습니다.')
                path = Path(tmp) / name
                if entry.isdir():
                    path.mkdir(parents=True, exist_ok=True)
                else:
                    path.parent.mkdir(parents=True, exist_ok=True)
                    with path.open('xb') as out:
                        shutil.copyfileobj(archive.extractfile(entry), out)
                    path.chmod(0o755 if path.suffix == '.sh' else 0o644)
        yield directory


def archive_download(root, files):
    # Keep the two input locations available for the next upgrade. Never replace existing files.
    directory = root / 'upgrade/completed'
    if directory.resolve() != directory:
        raise ValueError('배포 파일 보관 경로에 심볼릭 링크를 사용할 수 없습니다.')
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    linked = {}
    try:
        for source, original in files.items():
            current = source.lstat()
            if (not os.path.samestat(original, current) or original.st_size != current.st_size
                    or original.st_mtime_ns != current.st_mtime_ns):
                raise ValueError('작업 중 반입 파일이 변경되었습니다: ' + source.name)
            target = directory / source.name
            os.link(source, target, follow_symlinks=False)
            linked[source] = target
        # Both files are now present in completed, even if removing the originals fails.
        for source, target in linked.items():
            if not os.path.samestat(source.lstat(), target.lstat()):
                raise ValueError('작업 중 반입 파일이 변경되었습니다: ' + source.name)
            source.unlink()
    except (OSError, ValueError, KeyboardInterrupt):
        for source, target in linked.items():
            if not source.exists():
                os.link(target, source)
            if os.path.samestat(source.lstat(), target.lstat()):
                target.unlink()
        raise
    print(f'반입한 tar와 .sha256 보관 완료: {directory}', flush=True)


def apply_package(root, package, check=False):
    files = {}
    expected = download_tag(package)
    if expected and not package.is_file():
        raise ValueError('배포 tar 파일을 확인하세요: ' + package.name)
    if not check and expected and package.parent in (root, root / 'upgrade'):
        for path in (package, package.with_name(package.name + '.sha256')):
            if not path.is_file() or path.is_symlink():
                raise ValueError('반입한 tar와 체크섬은 일반 파일이어야 합니다.')
            files[path] = path.lstat()
    with unpack(package) as incoming:
        if (incoming / 'deployment-target').exists():
            raise ValueError('새 배포본에서는 설치 방식을 선택하지 마세요.')
        if expected and expected != application(incoming, checksums(incoming))[0]:
            raise ValueError('tar 파일 이름의 버전 또는 CPU가 IMAGES.txt와 다릅니다: ' + package.name)
        upgrade(root, incoming, check)
    if files:
        try:
            archive_download(root, files)
        except (OSError, ValueError) as error:
            raise ValueError('WAS는 정상입니다. 반입 파일만 보관하지 못했습니다. '
                             f'{package.parent}와 {root / "upgrade/completed"}를 확인하세요. {error}') from None


if __name__ == '__main__':
    os.umask(0o077)
    signal.signal(signal.SIGTERM, interrupt)
    parser = argparse.ArgumentParser(prog='./scripts/upgrade.sh', description='설치 폴더의 새 배포본으로 WAS와 운영 스크립트를 교체합니다.')
    parser.add_argument('directory', nargs='?', help='새 배포본에서 실행하면 기존 설치 폴더, 기존 설치에서 실행하면 새 tar 또는 배포본 폴더')
    parser.add_argument('--check', action='store_true', help='교체하지 않고 설치 상태와 새 배포본을 점검')
    args = parser.parse_args()
    try:
        root, package = directories(Path(__file__).resolve().parent.parent, Path.cwd(), args.directory)
        if not (root / '.vault/ready').is_file():
            raise ValueError(f'{root}에 .vault/ready가 없습니다. 기존 설치 폴더와 숨김 파일을 확인하세요.')
        print(f'기존 설치: {root}\n새 배포본: {package}', flush=True)
        with (root / '.install.lock').open('a') as install, (root / '.vault/.lock').open('a') as vault:
            for lock in (install, vault):
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            apply_package(root, package, args.check)
    except BlockingIOError:
        sys.exit('다른 설치 또는 설정 작업이 진행 중입니다.')
    except (OSError, ValueError, tarfile.TarError) as error:
        sys.exit(str(error))
