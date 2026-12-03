#!/usr/bin/env python3
"""Initialize and verify the encrypted credentials of an offline installation."""
import argparse
import base64
import fcntl
import getpass
import os
import re
import secrets
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APPLICATION = ('META_PASSWORD', 'CRUD_PASSWORD', 'QUERY_PASSWORD', 'DDL_PASSWORD', 'MIGRATION_PASSWORD')
GROUPS = {'application': APPLICATION, 'postgres': ('POSTGRES_PASSWORD', 'BACKUP_PASSWORD', *APPLICATION),
          'backup': ('BACKUP_PASSWORD',)}
KEYS = ROOT / '.keys'
VAULT = ROOT / '.vault'


def run(args, data=None):
    result = subprocess.run(args, cwd=ROOT, input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if result.returncode:
        raise ValueError(f'{args[0]} failed ({result.returncode}). Check images, keys and files.')
    return result.stdout


def images(target):
    found = [line.split()[0] for line in (ROOT / 'IMAGES.txt').read_text().splitlines()
             if line.startswith('localhost/')]
    if len(found) != (2 if target == 'combined' else 1):
        raise ValueError('Check IMAGES.txt')
    for name in found:
        if subprocess.run(['podman', 'image', 'exists', name]).returncode:
            raise ValueError('Load the local OCI image first: ' + name)
    return found[-1]


def openssl(image, group, args, data=None):
    return run(['podman', 'run', '--rm', '--pull=never', '--network=none', '--user=0',
                '-i', '-v', f'{KEYS / group}:/key:rw,z', '--entrypoint', 'openssl', image, *args], data)


def atomic(path, data, mode=0o600):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        try:
            tmp.write(data)
            tmp.flush()
            os.fsync(tmp.fileno())
            os.chmod(tmp.name, mode)
            os.replace(tmp.name, path)
        finally:
            Path(tmp.name).unlink(missing_ok=True)


def read_settings():
    values = {}
    for line in (ROOT / '.env').read_text().splitlines():
        key, sep, value = line.partition('=')
        if not sep or key not in {*GROUPS['postgres'], 'ADMIN_PASSWORD'}:
            continue
        if key in values:
            raise ValueError('Duplicate ' + key)
        if value.startswith(("'", '"')) or '$' in value or ' #' in value:
            # Use the same dotenv parser as podman-compose for imported v0.1 values.
            try:
                from dotenv import dotenv_values
            except ImportError as exc:
                raise ValueError('Use the Python environment of podman-compose to import quoted .env values.') from exc
            value = dotenv_values(ROOT / '.env').get(key)
        values[key] = value
    return values


def prepare_key(image,group):
    directory=KEYS / group
    directory.mkdir(exist_ok=True, mode=0o755)
    private=directory / 'private.pem'
    if not private.exists():
        if (VAULT / group / 'secrets.cms').exists():
            raise ValueError('Restore the missing private key for ' + group)
        openssl(image,group,['req','-x509','-newkey','rsa:3072','-nodes','-days','3650',
                            '-subj','/CN=ApplContainer','-keyout','/key/new.pem','-out','/key/public.pem'])
        (directory / 'new.pem').replace(private)
    if not (directory / 'public.pem').is_file():
        raise ValueError('Restore the certificate for ' + group)
    # The parent .keys is private. The individually mounted key must be readable by the service UID.
    private.chmod(0o444)


def seal(image,group,path,values):
    raw=b''.join(key.encode()+b'='+base64.b64encode(value.encode())+b'\n' for key,value in values.items())
    encrypted=openssl(image,group,['cms','-encrypt','-binary','-aes-256-gcm','-outform','DER','/key/public.pem'],raw)
    if decrypt(image,group,encrypted) != raw:
        raise ValueError('Credential verification failed')
    atomic(path,encrypted,0o444)


def decrypt(image,group,data):
    return openssl(image,group,['cms','-decrypt','-binary','-inform','DER','-inkey','/key/private.pem'],data)


def initialize(image,groups,upgrade,project):
    existing = subprocess.run(['podman','volume','exists',project+'_database']).returncode == 0
    if 'postgres' in groups and existing and not upgrade:
        raise ValueError('Existing database volume. Use upgrade with the original .env.')
    supplied=read_settings()
    values={}
    for group in groups:
        for key in GROUPS[group]:
            if key not in values:
                value=supplied.get(key)
                shared = set(groups) != set(GROUPS) and key in APPLICATION
                if not value and (upgrade or shared) and key != 'BACKUP_PASSWORD':
                    value=getpass.getpass('Existing '+key+': ') if sys.stdin.isatty() else None
                    if not value: raise ValueError('Original credential required: '+key)
                values[key]=value or secrets.token_hex(32)
    if not upgrade and 'application' in groups:
        admin=supplied.get('ADMIN_PASSWORD') or getpass.getpass('Initial administrator password: ')
        if not admin:
            raise ValueError('Initial administrator password is required')
    for group in groups:
        prepare_key(image,group)
        directory=VAULT / group
        directory.mkdir(mode=0o755,exist_ok=True)
        directory.chmod(0o755)
        seal(image,group,directory/'secrets.cms',{key:values[key] for key in GROUPS[group]})
    if not upgrade and 'application' in groups:
        seal(image,'application',VAULT/'application'/'bootstrap.cms',{'ADMIN_PASSWORD':admin})
    atomic(VAULT/'ready',('\n'.join(groups)+'\n').encode())


def verify(image,groups):
    if not (VAULT/'ready').exists(): raise ValueError('Initialize credentials first')
    for group in groups:
        raw=decrypt(image,group,(VAULT/group/'secrets.cms').read_bytes())
        keys={line.partition(b'=')[0].decode() for line in raw.splitlines()}
        if keys!=set(GROUPS[group]): raise ValueError('Invalid credential set: '+group)
    initial=VAULT/'application'/'bootstrap.cms'
    if initial.exists(): decrypt(image,'application',initial.read_bytes())


def running_container(project, service):
    for label in ('io.podman.compose.project', 'com.docker.compose.project'):
        ids = run(['podman','ps','-q','--filter',f'label={label}={project}',
                   '--filter','label=com.docker.compose.service='+service]).decode().split()
        if len(ids) == 1:
            return ids[0]
    raise ValueError('Expected one running container: ' + service)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action',choices=['init','upgrade','check','finish','upgrade-db'])
    parser.add_argument('--db-container')
    parser.add_argument('--external',action='store_true')
    parser.add_argument('--project',default='applcontainer')
    args=parser.parse_args()
    marker = ROOT / 'deployment-target'
    target = marker.read_text().strip() if marker.exists() else 'combined'
    if target not in ('database', 'application', 'combined') or (args.external and target != 'combined'):
        raise ValueError('Check deployment-target and installation directory')
    image = images(target)
    groups = (['postgres','backup'] if target == 'database' else
              ['application'] if target == 'application' or args.external else list(GROUPS))
    if args.action == 'upgrade-db' and 'postgres' not in groups:
        raise ValueError('Run upgrade-db on the database server')
    os.umask(0o077)
    for path in (KEYS,VAULT):
        path.mkdir(mode=0o700,exist_ok=True)
        path.chmod(0o700)
    with (VAULT/'.lock').open('a') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX)
        if args.action in ('init','upgrade') and not (VAULT/'ready').exists():
            initialize(image,groups,args.action=='upgrade',args.project)
        verify(image,groups)
        if args.action=='upgrade-db':
            if not args.db_container: raise ValueError('Set --db-container to the existing PostgreSQL container')
            raw=decrypt(image,'backup',(VAULT/'backup'/'secrets.cms').read_bytes()).strip()
            password=raw.partition(b'=')[2]
            sql=(ROOT/'db/upgrade/prepare.sql').read_bytes()+(ROOT/'db/upgrade/backup-role.sql').read_bytes()
            run(['podman','exec','-i',args.db_container,'sh','-ec',
                 'IFS= read -r encoded; BACKUP_PASSWORD=$(printf %s "$encoded" | base64 -d); export BACKUP_PASSWORD; exec psql -X -U "${POSTGRES_USER:-postgres}" -d "$POSTGRES_DB"'],
                password+b'\n'+sql)
        if args.action=='finish':
            if 'application' in groups:
                cid = running_container(args.project, 'application')
                run(['podman','exec',cid,'curl','-fsS','http://127.0.0.1:8080/actuator/health/readiness'])
            else:
                cid = running_container(args.project, 'postgres')
                run(['podman','exec',cid,'pg_isready','-h','127.0.0.1','-U','postgres'])
                running_container(args.project, 'backup')
            path=ROOT/'.env'
            clean=[line for line in path.read_text().splitlines()
                   if not re.match(r'^[A-Z_]+_PASSWORD=',line)]
            atomic(path,('\n'.join(clean)+'\n').encode())
            (VAULT/'application'/'bootstrap.cms').unlink(missing_ok=True)
    print('Credential '+args.action+' complete')


if __name__=='__main__':
    try: main()
    except (OSError,ValueError) as error: sys.exit(str(error))
