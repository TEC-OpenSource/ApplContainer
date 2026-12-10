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
GROUPS = {'application': APPLICATION, 'postgres': ('POSTGRES_PASSWORD', *APPLICATION),
          'mysql': ('MYSQL_ROOT_PASSWORD', *APPLICATION)}
KEYS = ROOT / '.keys'
VAULT = ROOT / '.vault'


def run(args, data=None):
    result = subprocess.run(args, cwd=ROOT, input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if result.returncode:
        raise ValueError(f'{args[0]} failed ({result.returncode}). Check images, keys and files.')
    return result.stdout


def images(groups, engine):
    manifest = ROOT / 'IMAGES.txt'
    records = [line.split() for line in manifest.read_text().splitlines() if line.startswith('localhost/')]
    if (ROOT / 'deployment-engine').exists():
        selected = [('applcontainer' if group == 'application' else 'applcontainer-' + engine)
                    for group in groups]
        records = [r for r in records if r[0].split(':')[0].split('/')[-1] in selected]
    if len(records) != len(groups):
        raise ValueError('Check IMAGES.txt')
    for name, expected, platform in records:
        actual = run(['podman','image','inspect','--format','{{.Id}} {{.Os}}/{{.Architecture}}',name])
        if actual.decode().strip().replace('sha256:', '', 1) != expected.replace('sha256:', '', 1) + ' ' + platform:
            raise ValueError('Load the packaged OCI image: ' + name)
    return records[-1][0]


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
        if not sep or key not in {*GROUPS['postgres'], 'MYSQL_ROOT_PASSWORD', 'ADMIN_PASSWORD'}:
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
    volume = project + ('_mysql_database' if 'mysql' in groups else '_database')
    if ('postgres' in groups or 'mysql' in groups) and not upgrade and subprocess.run(
            ['podman','volume','exists',volume]).returncode == 0:
        raise ValueError('Existing database volume. Use upgrade with the original .env.')
    supplied=read_settings()
    values={}
    for group in groups:
        for key in GROUPS[group]:
            if key not in values:
                value=supplied.get(key)
                shared = len(groups) == 1 and key in APPLICATION
                if not value and (upgrade or shared):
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


def verify(image,groups,upgrade=False):
    if not (VAULT/'ready').exists(): raise ValueError('Initialize credentials first')
    for group in groups:
        raw=decrypt(image,group,(VAULT/group/'secrets.cms').read_bytes())
        keys={line.partition(b'=')[0].decode() for line in raw.splitlines()}
        if upgrade and group in ('postgres','mysql') and keys == {*GROUPS[group], 'BACKUP_PASSWORD'}:
            values = dict(line.split(b'=',1) for line in raw.splitlines())
            seal(image,group,VAULT/group/'secrets.cms',
                 {k:base64.b64decode(values[k.encode()],validate=True).decode() for k in GROUPS[group]})
            keys = set(GROUPS[group])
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
    parser.add_argument('--log-schema', default='log_data')
    parser.add_argument('--external',action='store_true')
    parser.add_argument('--project',default=os.environ.get('COMPOSE_PROJECT_NAME','applcontainer'))
    args=parser.parse_args()
    marker = ROOT / 'deployment-target'
    target = marker.read_text().strip() if marker.exists() else 'combined'
    if target not in ('database', 'application', 'combined') or (args.external and target != 'combined'):
        raise ValueError('Check deployment-target and installation directory')
    engine_file = ROOT / 'deployment-engine'
    engine = engine_file.read_text().strip() if engine_file.exists() else 'postgres'
    if engine not in ('mysql','postgres'):
        raise ValueError('Select an installation profile first')
    groups = ([engine] if target == 'database' else
              ['application'] if target == 'application' or args.external else ['application',engine])
    image = images(groups, engine)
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
        verify(image,groups,args.action=='upgrade')
        if args.action == 'upgrade':
            atomic(VAULT/'ready',('\n'.join(groups)+'\n').encode())
        if args.action=='upgrade-db':
            if not args.db_container: raise ValueError('Set --db-container to the existing PostgreSQL container')
            run(['podman','exec','-i',args.db_container,'sh','-ec',
                 'exec psql -X -U "${POSTGRES_USER:-postgres}" -d "$POSTGRES_DB" -v log_schema="$1"',
                 'sh',args.log_schema], (ROOT/'db/upgrade/prepare.sql').read_bytes())
        if args.action=='finish':
            if 'application' in groups:
                cid = running_container(args.project, 'application')
                run(['podman','exec',cid,'curl','-fsS','http://127.0.0.1:8080/actuator/health/readiness'])
            else:
                cid = running_container(args.project, engine)
                probe = ['mysqladmin','--protocol=tcp','ping','--silent'] if engine == 'mysql' else ['pg_isready','-h','127.0.0.1','-U','postgres']
                run(['podman','exec',cid,*probe])
            path=ROOT/'.env'
            clean=[line for line in path.read_text().splitlines()
                   if not re.match(r'^(?:[A-Z_]+_PASSWORD=|(?:MYSQL_)?BACKUP_[A-Z_]+=)',line)]
            atomic(path,('\n'.join(clean)+'\n').encode())
            (VAULT/'application'/'bootstrap.cms').unlink(missing_ok=True)
    print('Credential '+args.action+' complete')


if __name__=='__main__':
    try: main()
    except (OSError,ValueError) as error: sys.exit(str(error))
