#!/usr/bin/env python3
"""Start and stop the containers belonging to this FULL installation."""
import fcntl
import json
import os
import subprocess
import sys
import time
from pathlib import Path

from credentials import ROOT, VAULT, check_full_properties, check_port, read_settings


def podman(*args):
    return subprocess.check_output(['podman', *args], text=True).strip()


def containers(project, engine):
    ids = set()
    for label in ('io.podman.compose.project', 'com.docker.compose.project'):
        ids.update(podman('ps', '-aq', '--filter', f'label={label}={project}').split())
    if not ids:
        return {}
    result = {}
    for item in json.loads(podman('container', 'inspect', *sorted(ids))):
        service = item['Config']['Labels'].get('com.docker.compose.service')
        if service not in (engine, 'application') or service in result:
            raise ValueError('같은 프로젝트에 다른 컨테이너가 있습니다. COMPOSE_PROJECT_NAME을 확인하세요.')
        mounts = {m['Destination']: m for m in item['Mounts']}
        source = mounts.get('/run/appl-vault', {}).get('Source')
        if not source or Path(source).resolve() != (VAULT / service).resolve():
            raise ValueError(f'{service} 컨테이너의 설치 경로가 다릅니다. 프로젝트 이름과 .vault 경로를 확인하세요.')
        result[service] = item
    return result


def needs_creation(current, engine, db_port, web_port):
    if engine not in current or 'application' not in current:
        return True
    labels = current[engine]['Config']['Labels']
    old_port = labels.get('dev.applcontainer.db-port', '5432' if engine == 'postgres' else '3306')
    bindings = current['application']['HostConfig'].get('PortBindings') or {}
    ports = bindings.get('8080/tcp') or []
    return old_port != db_port or not any(str(p['HostPort']) == web_port for p in ports)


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


def stop(project, engine, reset=False):
    current = containers(project, engine)
    if reset:
        if not current:
            print('초기화할 컨테이너가 없습니다.')
            return
        check_volume(project, engine, current)
    for service in ('application', engine):
        if service in current and current[service]['State']['Running']:
            podman('stop', current[service]['Id'])
    if reset:
        remove_containers(current, engine)
        print(f'{project} 컨테이너 초기화 완료. DB와 설정은 유지했습니다. sh scripts/start.sh로 다시 기동하세요.')


def start(project, engine):
    port = check_full_properties(engine)
    web = read_settings({'APP_PORT'}).get('APP_PORT', '8080')
    check_port('APP_PORT', web)
    if port != ('5432' if engine == 'postgres' else '3306') and 'dev.applcontainer.db-port' not in (ROOT / 'compose.yaml').read_text():
        raise ValueError('현재 compose.yaml은 내부 DB 포트 변경을 지원하지 않습니다. FULL 설치 파일을 확인하세요.')
    current = containers(project, engine)
    check_volume(project, engine, current)
    if needs_creation(current, engine, port, web):
        if current:
            if any(c['State']['Running'] for c in current.values()):
                raise ValueError('컨테이너 구성이나 포트가 변경됐습니다. sh scripts/stop.sh 후 sh scripts/start.sh를 실행하세요.')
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
        if needs_creation(current, engine, port, web):
            raise ValueError('포트가 적용되지 않았습니다. compose.yaml과 DB_PORT, APP_PORT 설정을 확인하세요.')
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
        if engine not in ('postgres', 'mysql') or (ROOT / 'deployment-target').read_text().strip() != 'full':
            raise ValueError('FULL 설치 디렉터리와 DB 종류를 확인하세요.')
        with (ROOT / '.install.lock').open('a') as installation:
            fcntl.flock(installation, fcntl.LOCK_EX)
            if sys.argv[1] in ('stop', 'reset'):
                stop(sys.argv[2], engine, reset=sys.argv[1] == 'reset')
            elif sys.argv[1] == 'start':
                with (VAULT / '.lock').open('a') as lock:
                    fcntl.flock(lock, fcntl.LOCK_EX)
                    start(sys.argv[2], engine)
    except subprocess.CalledProcessError as error:
        sys.exit(error.returncode)
    except (OSError, ValueError) as error:
        sys.exit(str(error))
