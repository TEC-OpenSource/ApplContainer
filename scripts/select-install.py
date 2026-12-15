#!/usr/bin/env python3
"""Select the installation role and load only its offline images."""
import argparse
import fcntl
import os
from pathlib import Path
import subprocess
import sys

from credentials import atomic, full_properties, INSTALL_MODES, ROOT


def select(engine, role):
    if engine not in ('postgres', 'mysql') or role not in INSTALL_MODES:
        raise ValueError('Select FULL or Application for PostgreSQL or MySQL.')
    directory = ROOT / 'compose' / engine
    manifest = (ROOT / 'IMAGES.txt').read_text().splitlines()
    settings = {
        '.env': (ROOT / '.env.example').read_bytes(),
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
    tls = ROOT / 'db-tls'
    if not tls.exists():
        tls.mkdir()
        tls.chmod(0o755)
    if role == 'full':
        print(f'{engine} / FULL 준비 완료. .env를 확인한 뒤 sh scripts/start.sh를 실행하세요.')
    else:
        print(f'{engine} / Application 준비 완료. .env와 db.properties를 확인한 뒤 README.txt를 따르세요.')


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
