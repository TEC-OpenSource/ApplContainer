#!/usr/bin/env python3
"""Manage the containers belonging to an offline installation."""
import fcntl
import json
import os
import subprocess
import sys
import time
from pathlib import Path

from credentials import (IM_FINGERPRINT, IM_KEY, IM_TARGET, ROOT, VAULT, atomic, check_full_properties,
                         check_port, env_path, prepare_im_key, read_settings, with_was_settings)


# Only compare public values baked into the container by Compose. Application
# reads its DB connection and pool from the encrypted files at each WAS start.
WAS_DEFAULTS = {
    'APP_BIND': '0.0.0.0', 'APP_PORT': '8080', 'ADMIN_USERNAME': 'admin',
    'GRID_LIMIT': '3000', 'QUERY_LIMIT': '10000', 'QUERY_TIMEOUT': '10',
    'QUERY_CONCURRENCY': '3', 'EXCEL_FILE_LIMIT': '4MB',
    'EXCEL_REQUEST_LIMIT': '5MB', 'EXCEL_ROW_LIMIT': '10000',
    'EXCEL_UNCOMPRESSED_LIMIT': '16MB',
}


def was_settings(full=False):
    configured = read_settings(WAS_DEFAULTS)
    values = {key: configured.get(key) or default for key, default in WAS_DEFAULTS.items()}
    check_port('APP_PORT', values['APP_PORT'])
    if full:
        # check_full_properties has already validated the FULL file.
        for line in (ROOT / 'db.properties').read_text(encoding='utf8').splitlines():
            key, _, value = line.partition('=')
            if key in ('DB_POOL_SIZE', 'DB_CONNECTION_TIMEOUT_MS'):
                values[key] = value
    return values


def changed_settings(item, expected):
    env = dict(entry.split('=', 1) for entry in item['Config'].get('Env', []) if '=' in entry)
    # A WAS upgraded from an older package already uses the same default when this key is absent.
    env.setdefault('EXCEL_UNCOMPRESSED_LIMIT', WAS_DEFAULTS['EXCEL_UNCOMPRESSED_LIMIT'])
    bindings = item['HostConfig'].get('PortBindings') or {}
    ports = bindings.get('8080/tcp') or []
    changed = [key for key, value in expected.items()
               if key not in ('APP_PORT', 'APP_BIND') and env.get(key) != value]
    if len(ports) != 1 or str(ports[0]['HostPort']) != expected['APP_PORT']:
        changed.append('APP_PORT')
    if len(ports) != 1 or (ports[0].get('HostIp') or '0.0.0.0') != expected['APP_BIND'].strip('[]'):
        changed.append('APP_BIND')
    if (ROOT / IM_FINGERPRINT).exists() and not any(
            m['Destination'] == IM_TARGET and m.get('Source') == str(ROOT / IM_KEY) and not m.get('RW')
            for m in item.get('Mounts', [])):
        changed.append('IM_SETTINGS_KEY')
    return changed


def check_applied(current, settings):
    changed = changed_settings(current['application'], settings)
    if changed:
        raise ValueError('컨테이너에 반영되지 않은 설정: ' + ', '.join(changed)
                         + '. 환경변수와 compose.yaml을 확인하세요.')


def podman(*args):
    return subprocess.check_output(['podman', *args], text=True).strip()


def service_mounts(service):
    return {
        '/run/appl-key.pem': Path('.keys') / service / 'private.pem',
        '/run/appl-vault': Path('.vault') / service,
        '/opt/appl-scripts': Path('scripts'),
    }


def inspect_project(project, engine):
    ids = set()
    for label in ('io.podman.compose.project', 'com.docker.compose.project'):
        ids.update(podman('ps', '-aq', '--filter', f'label={label}={project}').split())
    if not ids:
        return {}, ROOT
    result = {}
    roots = set()
    differences = []
    for item in json.loads(podman('container', 'inspect', *sorted(ids))):
        labels = item['Config']['Labels']
        service = labels.get('com.docker.compose.service')
        if not service or service not in (engine, 'application') or service in result:
            raise ValueError('같은 프로젝트에 다른 컨테이너가 있습니다. COMPOSE_PROJECT_NAME을 확인하세요.')
        mounts = {m['Destination']: m for m in item['Mounts']}
        for destination, relative in service_mounts(service).items():
            source = Path(mounts.get(destination, {}).get('Source') or '')
            if not source.is_absolute() or source.parts[-len(relative.parts):] != relative.parts:
                raise ValueError(f'{service} 컨테이너의 설치 경로를 확인하세요: {destination}')
            root = source.parents[len(relative.parts) - 1].resolve()
            roots.add(root)
            if root != ROOT:
                differences.append(f'{destination} 이전 경로: {source}, 현재 경로: {ROOT / relative}')
        result[service] = item
    if len(roots) != 1:
        raise ValueError('컨테이너의 설치 경로가 서로 다릅니다.\n' + '\n'.join(differences))
    return result, roots.pop()


def containers(project, engine):
    current, origin = inspect_project(project, engine)
    if origin != ROOT:
        raise ValueError(f'컨테이너의 설치 경로가 다릅니다. 이전 경로: {origin}, 현재 경로: {ROOT}')
    return current


def check_version(current):
    from upgrade import application, check_was_image, checksums
    expected = application(ROOT, checksums(ROOT))
    check_was_image(ROOT, expected, current.get('application'))
    return expected[0]


def protect_database(project, engine):
    required = ['db.properties', 'compose.yaml', env_path(ROOT).name, '.vault/ready']
    for service in ('application', engine):
        required.extend((f'.keys/{service}/private.pem', f'.keys/{service}/public.pem',
                         f'.vault/{service}/secrets.cms'))
    missing = [name for name in required if not (ROOT / name).is_file()]
    if not missing and (VAULT / 'ready').read_text().splitlines() == ['application', engine]:
        return
    for suffix in ('_database', '_mysql_database'):
        volume = project + suffix
        result = subprocess.run(['podman', 'volume', 'exists', volume])
        if result.returncode == 0:
            raise ValueError(f'FULL 기동 중단: {project} 프로젝트의 기존 DB 볼륨({volume})을 확인했습니다. '
                             '컨테이너와 볼륨은 변경하지 않았습니다. 원래 설치의 env.properties, db.properties, '
                             '.keys와 .vault를 함께 복원한 뒤 ./scripts/start.sh를 실행하세요. '
                             '원본이 없으면 볼륨을 보존하고 docs/operations/TROUBLESHOOTING.txt 15번을 확인하세요.')
        if result.returncode != 1:
            raise ValueError(f'DB 볼륨 {volume}을 확인할 수 없어 기동을 중단합니다. Podman 상태를 확인하세요.')


def verify_application(item, project, origin):
    from upgrade import TAG, application_entrypoint
    config = item['Config']
    labels = config.get('Labels') or {}
    mounts = item['Mounts']
    required = service_mounts('application')
    sources = {m['Destination']: m.get('Source') for m in mounts if m.get('Type') == 'bind'}
    allowed = set(required) | {'/etc/appl-tls', IM_TARGET, '/run/appl-private'}
    # Report the failed checks without exposing commands, credentials or DB URLs.
    issues = []
    if item.get('Name', '').lstrip('/') != project + '_application_1':
        issues.append('컨테이너 이름(Name)')
    if (labels.get('com.docker.compose.project') != project
            or labels.get('io.podman.compose.project', project) != project):
        issues.append('Compose 프로젝트(project)')
    if labels.get('com.docker.compose.service') != 'application':
        issues.append('Compose 서비스(service)')
    if labels.get('com.docker.compose.project.working_dir') != str(origin):
        issues.append('설치 경로(working_dir)')
    if not TAG.fullmatch(item.get('ImageName') or ''):
        issues.append('WAS 이미지(ImageName)')
    if not application_entrypoint(config.get('Entrypoint')):
        issues.append('WAS 시작 명령(Config.Entrypoint)')
    if item.get('Dependencies') or any(s.startswith('DB_URL=') for s in config.get('Env') or []):
        issues.append('FULL 또는 다른 컨테이너 연결(Dependencies, DB_URL)')
    for dest, path in required.items():
        if sources.get(dest) != str(origin / path):
            issues.append('필수 마운트 ' + dest)
    if any(m.get('Type') not in ('bind', 'tmpfs') or m['Destination'] not in allowed for m in mounts):
        issues.append('추가 볼륨 또는 마운트(Mounts)')
    if issues:
        raise ValueError('Application WAS 교체 중단. 배포본과 다른 항목: ' + ', '.join(issues)
                         + '. docs/operations/TROUBLESHOOTING.txt 15번을 확인하세요.')


def replacement(project, preflight=False):
    # A new selection has no installation record or keys. Pin the exact container
    # before the DB probe creates keys, so a retry cannot replace another WAS.
    from upgrade import version
    pending = ROOT / '.was-replace'
    if (ROOT / '.was-upgrade').exists():
        raise ValueError('이전 업그레이드가 완료되지 않았습니다. .was-upgrade와 컨테이너 상태를 확인하세요.')
    if (ROOT / '.install-state.json').exists():
        return None
    if not pending.exists() and (not preflight or (VAULT / 'ready').exists()
            or (VAULT / 'application/secrets.cms').exists() or (ROOT / '.keys/application/private.pem').exists()):
        return None
    current, origin = inspect_project(project, None)
    old = current.get('application')
    if not old:
        if pending.exists():
            raise ValueError('교체할 기존 WAS가 없습니다. 프로젝트와 .was-replace를 확인하세요.')
        if project + '_application_1' in podman('ps', '-a', '--format', '{{.Names}}').split():
            raise ValueError('이름이 같지만 프로젝트를 확인할 수 없는 컨테이너가 있습니다. 교체하지 않습니다.')
        return None
    verify_application(old, project, origin)
    expected = check_version({})
    if version(old['ImageName']) > version(expected):
        raise ValueError('실행 중인 버전보다 낮은 WAS로 자동 교체할 수 없습니다.')
    if pending.exists() and (pending.is_symlink() or pending.read_text() != old['Id']):
        raise ValueError('점검한 WAS와 현재 WAS가 다릅니다. 프로젝트와 .was-replace를 확인하세요.')
    if preflight:
        atomic(pending, old['Id'].encode())
        print(f'Application 재설치: {old["ImageName"]} ({origin}) -> {expected} ({ROOT}). '
              'DB 접속 확인 후 같은 프로젝트의 WAS만 교체합니다.', flush=True)
    return old, origin


def replace_application(project, old, origin):
    from upgrade import inspect, wait_ready
    previous, name = old['Id'], old['Name'].lstrip('/')
    settings = was_settings()
    running = old['State']['Running']
    # Compose up may remove containers with a different configuration hash.
    # Keep the old container until the replacement has passed all health checks.
    renamed = False
    candidate = None
    try:
        if running:
            podman('stop', previous)
        podman('rename', previous, name + '-previous-' + previous[:12])
        renamed = True
        subprocess.run(['sh', 'scripts/compose.sh', '-p', project, '-f', 'compose.yaml', 'run',
                        '-d', '-T', '--no-deps', '--service-ports', '--name', name, 'application'], check=True)
        item, = inspect(name)
        verify_application(item, project, ROOT)
        candidate = item['Id']
        check_version({'application': item})
        check_applied({'application': item}, settings)
        wait_ready(candidate)
        podman('rm', previous)
    except (Exception, KeyboardInterrupt) as failure:
        try:
            original, = inspect(previous)
            if renamed and not candidate and podman('ps', '-aq', '--filter', 'name=^' + name + '$'):
                item, = inspect(name)
                verify_application(item, project, ROOT)
                candidate = item['Id']
            if candidate and candidate != previous:
                podman('stop', candidate)
                podman('rm', candidate)
            if original['Name'].lstrip('/') != name:
                podman('rename', previous, name)
            restored = original['State']['Running']
            if (running and not restored and origin != ROOT and (origin / '.keys/application/private.pem').is_file()
                    and (origin / '.vault/application/secrets.cms').is_file()):
                podman('start', previous)
                wait_ready(previous, restoring=True)
                restored = True
        except (ValueError, OSError, subprocess.CalledProcessError) as error:
            raise ValueError(f'WAS 교체 복구 중단. podman ps -a에서 기존 WAS {previous[:12]}와 {name}을 확인하세요. '
                             'docs/operations/TROUBLESHOOTING.txt 15번을 참고하세요.') from error
        status = '기존 WAS를 다시 기동했습니다.' if restored else '기존 컨테이너를 중지 상태로 보존했습니다.'
        raise ValueError(f'새 WAS 기동 실패. {status} {failure}') from None
    (ROOT / '.was-replace').unlink()
    print('새 WAS의 상태와 로그인 응답을 확인하고 이전 WAS 컨테이너를 삭제했습니다.', flush=True)


def installation(project, engine, root):
    return {'project': project, 'target': 'full' if engine else 'application',
            'database': (ROOT / 'deployment-engine').read_text().strip(), 'directory': str(root)}


def remember_installation(project, engine):
    path = ROOT / '.install-state.json'
    data = json.dumps(installation(project, engine, ROOT)).encode()
    if not path.exists() or path.read_bytes() != data:
        atomic(path, data)


def startup_project(project, engine, preflight=False):
    current, origin = inspect_project(project, engine)
    state = ROOT / '.install-state.json'
    if state.exists():
        saved = json.loads(state.read_text())
        expected = installation(project, engine, origin)
        if not isinstance(saved, dict) or any(saved.get(k) != expected[k] for k in ('project', 'target', 'database')):
            raise ValueError('기존 설치 기록과 프로젝트 이름 또는 설치 방식이 다릅니다.')
        if current and origin != ROOT and saved.get('directory') != str(origin):
            raise ValueError('기존 설치 기록과 컨테이너가 다릅니다. 프로젝트 이름과 설치 경로를 확인하세요.')
    if origin == ROOT:
        return current, False

    # A copy or another deployment with the same Compose name is not a move.
    if preflight:
        print(f'설치 경로 변경: {origin} -> {ROOT}', flush=True)
    try:
        origin.lstat()
    except FileNotFoundError:
        pass
    else:
        raise ValueError('이전 설치 경로가 남아 있어 컨테이너를 교체하지 않습니다. 프로젝트 이름을 확인하세요.')
    if (ROOT / '.was-upgrade').exists():
        raise ValueError('이전 WAS 업그레이드 상태를 먼저 확인하세요.')
    for path in (ROOT / 'compose.yaml', env_path(ROOT), ROOT / 'db.properties', ROOT / 'scripts/start-service.sh'):
        if not path.is_file():
            raise ValueError(f'기존 설치 파일을 확인하세요: {path}')
    groups = ['application', engine] if engine else ['application']
    ready = VAULT / 'ready'
    if set(current) != set(groups):
        raise ValueError(f'설치에 필요한 컨테이너: {groups}, 확인된 컨테이너: {sorted(current)}. '
                         '새 폴더에서 ./scripts/relocate.sh --check를 실행하세요.')
    if not ready.is_file() or ready.read_text().splitlines() != groups:
        raise ValueError(f'.vault/ready가 없거나 설치 구성과 다릅니다. 필요한 항목: {groups}. '
                         '새 폴더에서 ./scripts/relocate.sh --check를 실행하세요.')
    # v1.5 installations predate the local record. Require the original Compose
    # working directory and the exact packaged images, not just a project name.
    images = {line.split()[0]: line.split()[1] for line in (ROOT / 'IMAGES.txt').read_text().splitlines()
              if line.startswith('localhost/applcontainer') and len(line.split()) == 3}
    for service, item in current.items():
        labels = item['Config']['Labels']
        working = labels.get('com.docker.compose.project.working_dir')
        if (not working or Path(working).resolve() != origin or
                labels.get('com.docker.compose.project') != project or
                labels.get('io.podman.compose.project', project) != project):
            raise ValueError('기존 Compose 프로젝트와 설치 경로를 확인하세요.')
        dependencies = [current[engine]['Id']] if engine and service == 'application' else []
        if item.get('Dependencies') and item['Dependencies'] != dependencies:
            raise ValueError('다른 컨테이너에 연결된 설치입니다. 기존 프로젝트를 확인하세요.')
        image = images.get(item.get('ImageName'))
        if not image or image.replace('sha256:', '', 1) != item['Image'].replace('sha256:', '', 1):
            raise ValueError(f'{service} 이미지와 설치 기록이 다릅니다. IMAGES.txt를 확인하세요.')
        for path in (ROOT / '.keys' / service / 'private.pem', VAULT / service / 'secrets.cms'):
            if not path.is_file() or ROOT not in path.resolve().parents:
                raise ValueError(f'이동한 설치 폴더에서 기존 키와 암호문을 확인하세요: {path}')
    if engine and preflight:
        check_volume(project, engine, current)
    return current, True


def needs_creation(current, engine, db_port, settings):
    if engine not in current or 'application' not in current:
        return True
    labels = current[engine]['Config']['Labels']
    old_port = labels.get('dev.applcontainer.db-port', '5432' if engine == 'postgres' else '3306')
    return old_port != db_port or bool(changed_settings(current['application'], settings))


def check_volume(project, engine, current):
    volume = project + ('_database' if engine == 'postgres' else '_mysql_database')
    if engine in current:
        target = '/var/lib/postgresql' if engine == 'postgres' else '/var/lib/mysql'
        if not any(m['Destination'] == target and m.get('Name') == volume for m in current[engine]['Mounts']):
            raise ValueError(f'기존 DB 볼륨이 {volume}과 다릅니다. 설치 설정을 확인하세요.')
    if engine in current or not (VAULT / 'application/bootstrap.cms').exists():
        if subprocess.run(['podman', 'volume', 'exists', volume]).returncode:
            raise ValueError(f'기존 DB 볼륨 {volume}을 확인할 수 없습니다. 프로젝트 이름을 확인하세요.')


def remove_containers(current, engine):
    # Never use --force, --volumes or a project-wide prune.
    for service in ('application', engine):
        if service in current:
            podman('rm', current[service]['Id'])


def stop_containers(current, engine):
    for service in ('application', engine):
        if service in current and current[service]['State']['Running']:
            podman('stop', current[service]['Id'])


def stop(project, engine, reset=False):
    current = containers(project, engine)
    if reset:
        if not current:
            print('초기화할 컨테이너가 없습니다.')
            return
        check_volume(project, engine, current)
    stop_containers(current, engine)
    if reset:
        remove_containers(current, engine)
        print(f'{project} 컨테이너 초기화 완료. DB와 설정은 유지했습니다. ./scripts/start.sh로 다시 기동하세요.')


def start_application(project):
    current, moved = startup_project(project, None)
    settings = was_settings()
    changed = changed_settings(current['application'], settings) if current else []
    if moved:
        print('외부 DB는 유지하고 새 경로로 WAS를 다시 생성합니다.', flush=True)
        stop_containers(current, None)
    elif changed:
        if current['application']['State']['Running']:
            raise ValueError('WAS 설정이 변경됐습니다. ./scripts/stop.sh 후 ./scripts/start.sh를 실행하세요.')
        print('WAS 컨테이너를 다시 생성합니다. 변경 항목: ' + ', '.join(changed), flush=True)
    if moved or changed:
        remove_containers(current, None)
    command = ['start'] if current and not (moved or changed) else ['up', '--no-build', '-d']
    subprocess.run(['sh', 'scripts/compose.sh', '-p', project, '-f', 'compose.yaml', *command], check=True)
    current = containers(project, None)
    if 'application' not in current:
        raise ValueError('WAS 컨테이너가 생성되지 않았습니다. Compose 실행 결과를 확인하세요.')
    check_applied(current, settings)
    if not current['application']['State']['Running']:
        raise ValueError('WAS 기동에 실패했습니다. APP_BIND, APP_PORT와 위 Podman 오류를 확인하세요.')


def start(project, engine):
    port = check_full_properties(engine)
    settings = was_settings(full=True)
    if port != ('5432' if engine == 'postgres' else '3306') and 'dev.applcontainer.db-port' not in (ROOT / 'compose.yaml').read_text():
        raise ValueError('현재 compose.yaml은 내부 DB 포트 변경을 지원하지 않습니다. FULL 설치 파일을 확인하세요.')
    current, moved = startup_project(project, engine)
    check_volume(project, engine, current)
    if moved or needs_creation(current, engine, port, settings):
        if current:
            if moved:
                stop_containers(current, engine)
            elif any(c['State']['Running'] for c in current.values()):
                raise ValueError('컨테이너 구성이나 포트가 변경됐습니다. ./scripts/stop.sh 후 ./scripts/start.sh를 실행하세요.')
            # podman-compose 1.0.6 cannot reconcile partial projects on newer Podman.
            # Only remove stopped containers from this installation, never their volumes.
            print('컨테이너를 다시 생성합니다. 기존 DB 볼륨과 암호화 키는 유지합니다.', flush=True)
            remove_containers(current, engine)
        subprocess.run(['sh', 'scripts/compose.sh', '-p', project, '-f', 'compose.yaml',
                        'up', '--no-build', '--no-start'], check=True)
        current = containers(project, engine)
        for service in (engine, 'application'):
            if service not in current:
                raise ValueError(f'{service} 컨테이너가 생성되지 않았습니다. 위 podman create의 첫 Error를 확인하세요.')
        check_volume(project, engine, current)
        check_applied(current, settings)
        if needs_creation(current, engine, port, settings):
            raise ValueError('포트가 적용되지 않았습니다. compose.yaml과 DB_PORT 설정을 확인하세요.')
    else:
        print('기존 FULL 컨테이너를 사용합니다.', flush=True)

    database = current[engine]
    if not database['State']['Running']:
        podman('start', database['Id'])
    probe = (['pg_isready', '-h', '127.0.0.1', '-U', 'postgres', '-p', port] if engine == 'postgres'
             else ['mysqladmin', '--protocol=tcp', '--port=' + port, 'ping', '--silent'])
    for _ in range(90):
        if not subprocess.run(['podman', 'exec', database['Id'], *probe],
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
            break
        if podman('inspect', '--format', '{{.State.Running}}', database['Id']) != 'true':
            raise ValueError(f'{engine} DB가 종료됐습니다. podman logs --tail 80 {database["Id"][:12]}')
        time.sleep(2)
    else:
        raise ValueError(f'{engine} DB가 준비되지 않았습니다. podman logs --tail 80 {database["Id"][:12]}')
    if not current['application']['State']['Running']:
        podman('start', current['application']['Id'])


if __name__ == '__main__':
    try:
        os.chdir(ROOT)
        engine = (ROOT / 'deployment-engine').read_text().strip()
        target = (ROOT / 'deployment-target').read_text().strip()
        if engine not in ('postgres', 'mysql') or target not in ('full', 'application'):
            raise ValueError('설치 디렉터리와 DB 종류를 확인하세요.')
        if target == 'application':
            engine = None
        with (ROOT / '.install.lock').open('a') as installation_lock:
            fcntl.flock(installation_lock, fcntl.LOCK_EX)
            project = sys.argv[2]
            if sys.argv[1] == 'check':
                if engine:
                    protect_database(project, engine)
                prepare_im_key(ROOT, with_was_settings((ROOT / 'compose.yaml').read_text()), check=True)
                if engine or not replacement(project, preflight=True):
                    current, _ = startup_project(project, engine, preflight=True)
                    print('기동할 WAS: ' + check_version(current), flush=True)
            elif sys.argv[1] == 'stop' or (sys.argv[1] == 'reset' and engine):
                stop(project, engine, reset=sys.argv[1] == 'reset')
            elif sys.argv[1] == 'start':
                with (VAULT / '.lock').open('a') as lock:
                    fcntl.flock(lock, fcntl.LOCK_EX)
                    if engine:
                        start(project, engine)
                    else:
                        previous = replacement(project)
                        if previous:
                            replace_application(project, *previous)
                        else:
                            start_application(project)
                    check_version(containers(project, engine))
                    remember_installation(project, engine)
            else:
                raise ValueError('설치 방식과 실행 명령을 확인하세요.')
    except subprocess.CalledProcessError as error:
        sys.exit(error.returncode)
    except (OSError, ValueError) as error:
        sys.exit(str(error))
