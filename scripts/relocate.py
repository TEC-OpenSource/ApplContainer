#!/usr/bin/env python3
"""Reconnect an offline installation from its new directory on the same Podman host."""
import argparse
import fcntl
import hashlib
import json
import os
import re
import runpy
import shutil
import subprocess
import sys
import tempfile
from contextlib import ExitStack, contextmanager
from pathlib import Path


def required(root, name):
    path = root / name
    if not path.is_file() or path.resolve() != path:
        raise ValueError('기존 설치 파일을 확인하세요: ' + str(path))
    return path


@contextmanager
def locked(root):
    with ExitStack() as stack:
        for name in ('.install.lock', '.vault/.lock'):
            path = root / name
            if path.exists():
                stream = stack.enter_context(required(root, name).open('rb'))
                fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if (root / '.was-upgrade').exists():
            raise ValueError('진행 중인 WAS 업그레이드를 먼저 확인하세요.')
        yield


def discover(root, destination, engine, service, settings):
    # A directory name is not a Compose project name. Include stopped containers.
    selected = os.environ.get('COMPOSE_PROJECT_NAME')
    # Older Podman ps reporters do not expose the .Label template method.
    ids = service['podman']('ps', '-aq', '--filter', 'label=com.docker.compose.service=application').split()
    candidates = json.loads(service['podman']('container', 'inspect', *ids)) if ids else []
    projects = set()
    for item in candidates:
        labels = item['Config'].get('Labels') or {}
        project = labels.get('com.docker.compose.project')
        if isinstance(project, str) and re.fullmatch('[a-zA-Z0-9][a-zA-Z0-9_.-]*', project):
            projects.add(project)
    matches = []
    for project in sorted(projects):
        if selected and selected != project:
            continue
        try:
            current, old = service['inspect_project'](project, engine)
            app = current.get('application')
            if not app or (root != destination and root != old):
                continue
            if old == Path('/') or (old != root and os.path.lexists(old)):
                continue
            if not app.get('ImageName', '').startswith('localhost/applcontainer:'):
                continue
            check_containers(root, current, project, old, engine)
            if service['changed_settings'](app, settings):
                continue
            url = next((v for v in app['Config']['Env'] if v.startswith('DB_URL=')), '')
            if engine:
                prefix = 'DB_URL=jdbc:postgresql:' if engine == 'postgres' else 'DB_URL=jdbc:mysql:'
                if not url.startswith(prefix):
                    continue
                service['check_volume'](project, engine, current)
            elif url:
                continue
        except ValueError:
            # Other Compose applications can have a service named "application".
            continue
        matches.append((project, old, current))
    if not matches:
        raise ValueError('.install-state.json 복구에 사용할 WAS를 찾지 못했습니다. 기존 운영 계정, '
                         'COMPOSE_PROJECT_NAME, 이전 경로, 이미지, 포트와 DB 구성을 확인하세요.')
    if len(matches) != 1:
        names = ', '.join(project for project, _, _ in matches)
        raise ValueError(f'후보가 여러 개입니다: {names}. 기존 COMPOSE_PROJECT_NAME을 지정하세요.')
    return matches[0]


def installation(root, destination, service):
    target = required(root, 'deployment-target').read_text().strip()
    db = required(root, 'deployment-engine').read_text().strip()
    if target not in ('application', 'full') or db not in ('postgres', 'mysql'):
        raise ValueError('deployment-target과 deployment-engine을 확인하세요.')
    engine = db if target == 'full' else None
    settings = service['was_settings'](bool(engine))
    if not os.path.lexists(root / '.install-state.json'):
        project, old, current = discover(root, destination, engine, service, settings)
        return project, old, db, engine, current, True
    try:
        saved = json.loads(required(root, '.install-state.json').read_text())
    except json.JSONDecodeError:
        raise ValueError('.install-state.json 형식이 잘못되었습니다. 기존 설치 기록을 확인하세요.') from None
    if not isinstance(saved, dict) or saved.get('target') != target or saved.get('database') != db:
        raise ValueError('설치 기록과 설치 방식 또는 DB 종류가 다릅니다.')
    project = saved.get('project')
    if not isinstance(project, str) or not re.fullmatch('[a-zA-Z0-9][a-zA-Z0-9_.-]*', project):
        raise ValueError('설치 기록의 프로젝트 이름을 확인하세요.')
    if os.environ.get('COMPOSE_PROJECT_NAME') not in (None, '', project):
        raise ValueError('COMPOSE_PROJECT_NAME이 기존 설치 기록과 다릅니다.')
    old = Path(saved.get('directory') or '')
    if not old.is_absolute() or old.resolve() != old or old == Path('/'):
        raise ValueError('설치 기록의 기존 경로를 확인하세요.')
    current, origin = service['inspect_project'](project, engine)
    if current and origin != old:
        raise ValueError(f'컨테이너 경로가 설치 기록과 다릅니다: {origin}')
    return project, old, db, engine, current, False


def check_destination(root, destination, old, unpacked=False):
    if root != destination:
        if old != root or root in destination.parents or destination in root.parents:
            raise ValueError('--from에 기존 설치 경로를 지정하고 별도의 새 폴더에서 실행하세요.')
        if unpacked:
            check_package(root, destination)
        elif any(p != Path(__file__).resolve() or (root / p.name).exists() for p in destination.iterdir()):
            raise ValueError('새 폴더가 비어 있지 않습니다. 기존 파일을 덮어쓰지 않습니다.')
    elif old != root and os.path.lexists(old):
        raise ValueError('이전 경로가 남아 있습니다. 빈 새 폴더에서 --from으로 기존 설치를 지정하세요.')


def check_package(root, destination):
    from upgrade import HOST_TOOLS, application, checksums, verify
    for name in ('deployment-target', 'deployment-engine', 'compose.yaml', 'env.properties', '.env',
                 'db.properties', '.keys', '.vault', 'db/tls', 'im-secrets', '.install-state.json', '.was-upgrade'):
        if os.path.lexists(destination / name):
            raise ValueError(f'새 폴더에 기존 설정이 있습니다: {name}. 설치를 선택하지 않은 새 배포본을 사용하세요.')
    if any(p.is_symlink() for p in destination.rglob('*')):
        raise ValueError('새 배포본의 심볼릭 링크를 확인하세요.')
    installed, incoming = checksums(root), checksums(destination)
    old = application(root, installed)
    new = application(destination, incoming)
    if old[:3] != new[:3]:
        raise ValueError(f'경로 이동은 같은 WAS 버전과 CPU가 필요합니다. 기존 {old[0]}, 새 폴더 {new[0]}. '
                         '버전 변경은 upgrade.sh를 사용하세요.')
    for name in (*HOST_TOOLS, 'scripts/start-service.sh', 'archives/application.oci.tar'):
        verify(destination, incoming, name)
    if installed.get('scripts/start-service.sh') != incoming['scripts/start-service.sh']:
        raise ValueError('기존 설치와 새 배포본의 컨테이너 기동 방식이 다릅니다.')


def runtime_paths(root, destination, env):
    names = ['deployment-target', 'deployment-engine', 'compose.yaml', env.name, 'db.properties',
             '.keys', '.vault', '.install-state.json', 'db/tls', 'im-secrets']
    for match in re.finditer(r'(?m)^[ \t]*(?:export[ \t]+)?(?:DB_INIT_DIR|DB_TLS_DIR)=(.*)$', env.read_text()):
        value = match[1].strip()
        if not value:
            continue
        path = (root / value).resolve()
        if root in path.parents:
            name = str(path.relative_to(root))
            if not (destination / name).exists() and not any(
                    name == existing or name.startswith(existing + '/') for existing in names):
                names.append(name)
    return [name for name in names if (root / name).exists()]


def transfer(root, destination, env, engine, check):
    """Keep the new package in place. Only carry runtime files and the pinned FULL DB."""
    from upgrade import checksums, digest, verify
    names = runtime_paths(root, destination, env)
    installed, incoming = checksums(root), checksums(destination)
    # A WAS-only upgrade can leave an older DB image under the same WAS version.
    archive = f'archives/{engine}.oci.tar'
    pinned = engine and installed.get(archive) != incoming.get(archive)
    if engine:
        verify(root if pinned else destination, installed if pinned else incoming, archive)
    if check:
        return
    with tempfile.TemporaryDirectory(dir=destination, prefix='.relocate-') as tmp:
        stage = Path(tmp)
        for name in names:
            src, dst = root / name, stage / name
            dst.parent.mkdir(parents=True, exist_ok=True)
            if src.is_dir():
                shutil.copytree(src, dst)
            else:
                shutil.copy2(src, dst)
        if pinned:
            prefix = ('localhost/applcontainer-' + engine + ':', engine + ' source:')
            lines = [s for s in (destination / 'IMAGES.txt').read_text().splitlines() if not s.startswith(prefix)]
            lines.extend(s for s in (root / 'IMAGES.txt').read_text().splitlines() if s.startswith(prefix))
            (stage / 'IMAGES.txt').write_text('\n'.join(lines) + '\n')
            (stage / 'archives').mkdir()
            shutil.copyfile(root / archive, stage / archive)
            verify(stage, installed, archive)
            incoming[archive] = installed[archive]
            incoming['IMAGES.txt'] = digest(stage / 'IMAGES.txt')
            (stage / 'SHA256SUMS').write_text(''.join(f'{v}  {k}\n' for k, v in incoming.items()))
            names.extend([archive, 'IMAGES.txt', 'SHA256SUMS'])
        changed = []
        try:
            for name in names:
                target = destination / name
                target.parent.mkdir(parents=True, exist_ok=True)
                if target.exists():
                    if name not in (archive, 'IMAGES.txt', 'SHA256SUMS'):
                        raise ValueError('대상 폴더에 이미 설정이 있습니다: ' + name)
                    saved = stage / 'previous' / name
                    saved.parent.mkdir(parents=True, exist_ok=True)
                    os.link(target, saved)
                os.replace(stage / name, target)
                changed.append(name)
        except (OSError, ValueError, KeyboardInterrupt):
            for name in reversed(changed):
                os.replace(destination / name, stage / name)
                saved = stage / 'previous' / name
                if saved.exists():
                    os.replace(saved, destination / name)
            raise


def paths(root, old, destination, env):
    # Only rebase paths inside the previous installation. Keep external directories intact.
    text = env.read_text()
    for key in ('DB_INIT_DIR', 'DB_TLS_DIR'):
        if os.environ.get(key):
            raise ValueError(key + ' 환경변수를 해제하고 설치 설정 파일에서 경로를 확인하세요.')
        match = re.search(r'(?m)^([ \t]*(?:export[ \t]+)?' + key + r'=)(.*)$', text)
        if not match:
            continue
        value = match[2].strip()
        if not value:
            continue
        if any(c in value for c in ('"', "'", '$', ':')):
            raise ValueError(key + ' 경로를 확인하세요.')
        path = Path(value)
        if path.is_absolute() and (old == path or old in path.parents):
            relative = path.relative_to(old)
            if '..' in relative.parts:
                raise ValueError(key + ' 경로를 확인하세요.')
            value = str(destination / relative)
            text = text[:match.start(2)] + value + text[match.end(2):]
            path = relative
        if not (root / path).is_dir():
            raise ValueError(key + ' 디렉터리를 확인하세요: ' + str(root / path))
    return text


def check_vault(root, groups, image, db, credentials):
    if (root / '.vault/application/bootstrap.cms').exists():
        raise ValueError('최초 기동을 완료한 기존 설치만 이동할 수 있습니다.')
    for folder in ('.keys', '.vault'):
        found = {name for name in credentials.GROUPS if (root / folder / name).exists()}
        if found != set(groups):
            raise ValueError(f'{folder}의 서비스 구성이 다릅니다. 필요: {groups}, 확인: {sorted(found)}')
    ready = root / '.vault/ready'
    if os.path.lexists(ready):
        lines = required(root, '.vault/ready').read_text().splitlines()
        entries = [line.strip() for line in lines if line.strip()]
        if entries and set(entries) != set(groups):
            raise ValueError(f'.vault/ready가 다른 설치 구성을 가리킵니다. 기존 파일을 확인하세요. 필요: {groups}')
    else:
        lines = []
    for group in groups:
        for name in (f'.keys/{group}/private.pem', f'.keys/{group}/public.pem', f'.vault/{group}/secrets.cms'):
            required(root, name)
        try:
            values = credentials.read_vault(image, group)
        except ValueError:
            raise ValueError(f'{group}의 private.pem으로 secrets.cms를 열 수 없습니다. 원래 키와 암호문을 확인하세요.') from None
        if group == 'application':
            if len(groups) == 1:
                if not values.get(credentials.ENDPOINT, '').startswith('jdbc:' + ('postgresql' if db == 'postgres' else db) + ':'):
                    raise ValueError('외부 DB 접속 정보와 DB 종류를 확인하세요.')
                original = required(root, 'db.properties').read_text()
                updated, clean = credentials.native_values(original, db, values)
                if updated != values or clean != original:
                    raise ValueError('db.properties에 미적용 변경이 있습니다. 기존 설정으로 이동한 뒤 변경하세요.')
            elif (credentials.NATIVE_SETTINGS in values or
                  not values.keys() >= set(credentials.LOGINS) | set(credentials.APPLICATION)):
                raise ValueError('FULL 설치의 WAS 접속 정보를 확인하세요.')
            credentials.check_names(values, db)
        elif set(values) != set(credentials.GROUPS[group]):
            raise ValueError(group + '의 저장된 DB 계정 구성을 확인하세요.')
    if lines != groups:
        print('.vault/ready 복구 예정: ' + ', '.join(groups))
    return lines != groups


def validate(root, destination, service, credentials, unpacked=False):
    project, old, db, engine, current, rebuild = installation(root, destination, service)
    check_destination(root, destination, old, unpacked)
    groups = ['application', engine] if engine else ['application']
    print(f'{project} / {"FULL" if engine else "Application"} / {db}\n{old} -> {destination}', flush=True)
    for name in ('compose.yaml', 'IMAGES.txt', 'db.properties', 'scripts/start.sh', 'scripts/start-service.sh',
                 'scripts/compose.sh', 'scripts/WasDbProbe.java'):
        required(root, name)
    # Earlier installations can be moved with a newer standalone relocate.py.
    if 'check_version' in service:
        print('이동 후에도 같은 WAS를 사용합니다: ' + service['check_version'](current), flush=True)
    env = required(root, credentials.env_path(root).name)
    if hasattr(credentials, 'prepare_im_key'):
        credentials.prepare_im_key(root, (root / 'compose.yaml').read_text(), check=True)
    updated = paths(root, old, destination, env)
    if engine:
        credentials.check_full_properties(engine)
    if not current and root != destination:
        raise ValueError('기존 컨테이너를 찾지 못했습니다. 기존 운영 계정과 프로젝트를 확인하세요.')
    if not rebuild:
        check_containers(root, current, project, old, engine)
        if engine:
            service['check_volume'](project, engine, current)
    image = credentials.images(groups, db)
    repair = check_vault(root, groups, image, db, credentials)
    if rebuild:
        # A running WAS still sees the original bind mount after a directory rename.
        app = current['application']
        if app['State']['Running']:
            try:
                digest = service['podman']('exec', app['Id'], 'sha256sum', '/run/appl-vault/secrets.cms')
            except subprocess.CalledProcessError:
                raise ValueError('기존 WAS에 연결된 암호문을 확인할 수 없습니다. WAS 상태와 기존 마운트를 확인하세요.') from None
            expected = hashlib.sha256((root / '.vault/application/secrets.cms').read_bytes()).hexdigest()
            if not digest.startswith(expected + ' '):
                raise ValueError('실행 중인 WAS의 암호문과 이동한 폴더의 암호문이 다릅니다.')
        print(f'.install-state.json 복구 예정: {project} / {old}')
    if root != destination and any(p.is_symlink() for p in root.rglob('*')):
        raise ValueError('설치 폴더의 심볼릭 링크를 확인하세요. 자동 복사를 중단합니다.')
    print('기존 컨테이너: ' + (', '.join(current) or '없음') + ' / 키와 암호문 확인 완료', flush=True)
    return project, old, engine, current, env.name, updated, groups, rebuild, repair


def check_containers(root, current, project, old, engine):
    images = {r[0]: r[1] for r in map(str.split, (root / 'IMAGES.txt').read_text().splitlines())
              if len(r) == 3 and r[0].startswith('localhost/')}
    for name, item in current.items():
        labels = item['Config']['Labels']
        if (labels.get('com.docker.compose.project') != project
                or labels.get('io.podman.compose.project', project) != project
                or not labels.get('com.docker.compose.project.working_dir')
                or Path(labels['com.docker.compose.project.working_dir']).resolve() != old):
            raise ValueError(name + '의 Compose 프로젝트와 기존 설치 경로를 확인하세요.')
        if images.get(item['ImageName'], '').replace('sha256:', '') != item['Image'].replace('sha256:', ''):
            raise ValueError(f'{name} 이미지({item["ImageName"]})가 IMAGES.txt와 다릅니다. '
                             '기존 설치와 새 배포본을 섞지 말고 같은 버전으로 이동한 뒤 업그레이드하세요.')
        dependencies = [current[engine]['Id']] if engine in current and name == 'application' else []
        if item.get('Dependencies') and item['Dependencies'] != dependencies:
            raise ValueError('다른 컨테이너가 연결돼 있습니다.')


def start(root, project):
    subprocess.run(['sh', 'scripts/start.sh'], cwd=root, check=True,
                   env=dict(os.environ, COMPOSE_PROJECT_NAME=project), stdin=subprocess.DEVNULL)


def restore_source(service, source, destination, project, engine):
    current, origin = service['inspect_project'](project, engine)
    if current:
        if origin not in (source, destination):
            raise ValueError('기존 프로젝트와 다른 경로입니다. 복구 전에 컨테이너를 확인하세요.')
        check_containers(source, current, project, origin, engine)
        if engine:
            service['check_volume'](project, engine, current)
        if origin == destination:
            service['stop_containers'](current, engine)
            service['remove_containers'](current, engine)
    start(source, project)


def relocate(source, destination, check, unpacked=False):
    root = source or destination
    scripts = (destination if unpacked else root) / 'scripts'
    sys.path.insert(0, str(scripts))
    required(scripts, 'credentials.py')
    import credentials
    if unpacked:
        # Use the invoked tools, not Python files from a path discovered via container labels.
        credentials.ROOT, credentials.KEYS, credentials.VAULT = root, root / '.keys', root / '.vault'
    service = runpy.run_path(str(required(scripts, 'full-service.py')))
    recover = False
    try:
        with locked(root):
            project, old, engine, current, env, updated, groups, rebuild, repair = validate(
                root, destination, service, credentials, unpacked)
            if unpacked:
                transfer(root, destination, root / env, engine, check)
            if check:
                print('이동 점검 완료. 설정과 기존 서비스는 변경하지 않았습니다.')
                return
            if source and not unpacked:
                shutil.copytree(root, destination, dirs_exist_ok=True)
            if rebuild:
                # Preserve the old identity before teardown. start.sh records the new path on success.
                saved = service['installation'](project, engine, old)
                credentials.atomic(destination / '.install-state.json', json.dumps(saved).encode())
            if repair:
                credentials.atomic(destination / '.vault/ready', ('\n'.join(groups) + '\n').encode())
            if updated != (destination / env).read_text():
                credentials.atomic(destination / env, updated.encode())
            if current and old != destination:
                recover = bool(source and not repair and set(current) == set(groups)
                               and all(item['State']['Running'] for item in current.values()))
                service['stop_containers'](current, engine)
                service['remove_containers'](current, engine)
        start(destination, project)
    except (OSError, subprocess.CalledProcessError, KeyboardInterrupt) as error:
        if not recover:
            raise
        print('새 경로 기동 실패. 기존 설치 경로로 복구합니다.', file=sys.stderr)
        try:
            restore_source(service, source, destination, project, engine)
        except (OSError, ValueError, subprocess.CalledProcessError) as failure:
            raise ValueError('이동과 기존 경로 복구에 실패했습니다. 두 폴더를 보존하고 podman ps -a로 확인하세요.') from failure
        raise ValueError('이동에 실패해 기존 경로에서 다시 기동했습니다: ' + str(source)) from error
    print('이동 및 기동 완료: ' + str(destination))
    if source:
        print('기존 폴더를 보존했습니다. 이후에는 새 폴더에서만 운영하세요.')


def locations(home, current, source):
    if source:
        return source.resolve(strict=True), current, False
    # Keep standalone relocate.py compatible with installations predating relocate.sh.
    destination = home if (home / 'scripts/relocate.sh').is_file() else current
    if (destination / 'deployment-target').is_file():
        return None, destination, False
    from upgrade import find_installation
    return find_installation(), destination, True


if __name__ == '__main__':
    parser = argparse.ArgumentParser(prog='./scripts/relocate.sh', description='설치 경로를 변경합니다. WAS 버전은 유지됩니다.')
    parser.add_argument('--from', dest='source', type=Path, help='빈 현재 폴더로 가져올 기존 설치 경로')
    parser.add_argument('--check', action='store_true', help='기동하거나 설정을 변경하지 않고 점검')
    args = parser.parse_args()
    sys.dont_write_bytecode = True
    os.umask(0o077)
    try:
        source, destination, unpacked = locations(Path(__file__).resolve().parents[1], Path.cwd().resolve(), args.source)
        if source == destination:
            raise ValueError('새 폴더에서 실행하세요. 이미 옮겼다면 --from을 생략하세요.')
        relocate(source, destination, args.check, unpacked)
    except BlockingIOError:
        sys.exit('다른 설치 또는 설정 변경 작업이 진행 중입니다.')
    except subprocess.CalledProcessError as error:
        sys.exit(f'이동 작업 중 명령 실행에 실패했습니다. 종료 코드 {error.returncode}')
    except (ValueError, OSError) as error:
        sys.exit(str(error))
