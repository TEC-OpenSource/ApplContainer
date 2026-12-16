#!/usr/bin/env python3
"""Select the installation role and load only its offline images."""
import argparse
import fcntl
import os
from pathlib import Path
import subprocess
import sys

from credentials import atomic, env_path, full_properties, INSTALL_MODES, ROOT


def select(engine, role):
    if engine not in ('postgres', 'mysql') or role not in INSTALL_MODES:
        raise ValueError('Select FULL or Application for PostgreSQL or MySQL.')
    directory = ROOT / 'compose' / engine
    manifest = (ROOT / 'IMAGES.txt').read_text().splitlines()
    environment = env_path(ROOT).name
    settings = {
        environment: (ROOT / 'env.properties.example').read_bytes(),
        'db.properties': (full_properties(engine).encode('utf8') if role == 'full'
                          else (ROOT / 'db.properties.example').read_bytes()),
    }
    compose = (directory / (role + '.yaml')).read_bytes()
    markers = {'deployment-engine': engine, 'deployment-target': role}
    for name, value in markers.items():
        path = ROOT / name
        if path.exists() and path.read_text().strip() != value:
            raise ValueError('This directory already has another installation mode. Extract the archive in a new directory.')
    if not (ROOT / 'deployment-engine').exists() and any((ROOT / name).exists() for name in ('.keys','.vault','compose.yaml')):
        raise ValueError('Select the installation mode in a fresh directory before copying existing settings.')
    required = ['application', engine] if role == 'full' else ['application']
    for name in required:
        repository = 'localhost/applcontainer' + ('' if name == 'application' else '-' + name)
        entry, = [line.split() for line in manifest if line.startswith(repository + ':')]
        tag, image_id, platform = entry
        archive = ROOT / 'archives' / (name + '.oci.tar')
        subprocess.run(['podman','load','-i',str(archive)],check=True)
        actual = subprocess.check_output(['podman','image','inspect','--format','{{.Id}} {{.Os}}/{{.Architecture}}',tag],text=True)
        if actual.strip().replace('sha256:', '', 1) != image_id.replace('sha256:', '', 1)+' '+platform:
            raise ValueError('Loaded image does not match the archive manifest: '+tag)
    for name, value in markers.items():
        atomic(ROOT / name,(value+'\n').encode(),0o644)
    atomic(ROOT / 'compose.yaml',compose,0o644)
    for name, content in settings.items():
        if not (ROOT / name).exists():
            atomic(ROOT / name, content)
    tls = ROOT / 'db/tls'
    if not tls.exists():
        tls.mkdir()
        tls.chmod(0o755)
    if role == 'full':
        print(f'{engine} / FULL 준비 완료. {environment} 파일을 확인한 뒤 sh scripts/start.sh를 실행하세요.')
    else:
        print(f'{engine} / Application 선택 완료. WAS 설정 파일은 {environment}입니다.')
        print('ApplContainer를 처음 설치하면 DB 서버가 있어도 DBA 작업이 필요합니다.')
        print('  1. db.properties에서 계정명, 스키마·테이블 이름과 TLS 설정을 확인합니다. 인증서 경로는 db/tls/입니다.')
        print('  2. python3 scripts/configure-db.py')
        print('  3. 생성된 db/dba/와 대상 DB 이름을 DBA에게 전달하고 05-check.sql 결과를 확인합니다.')
        print('이미 ApplContainer가 설치된 DB라면 위 단계를 생략합니다. 설치 SQL을 다시 실행하지 마세요.')
        print('DB 준비가 끝나면 README.txt 2-2의 B에 따라 접속 정보를 입력하고 WAS를 기동하세요.')


if __name__ == '__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('engine',choices=('postgres','mysql'))
    parser.add_argument('role',type=str.lower,choices=INSTALL_MODES)
    args=parser.parse_args()
    os.umask(0o077)
    try:
        with (ROOT / '.install.lock').open('a') as lock:
            fcntl.flock(lock,fcntl.LOCK_EX)
            select(args.engine,args.role)
    except (ValueError,OSError,subprocess.CalledProcessError) as error:
        sys.exit(str(error))
