#!/usr/bin/env python3
"""Initialize and verify the encrypted credentials of an offline installation."""
import argparse
import base64
import fcntl
import getpass
import hashlib
import ipaddress
import os
import re
import secrets
import subprocess
import sys
import tempfile
import warnings
from urllib.parse import urlsplit
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
INSTALL_MODES = ('full', 'application')
LOGINS = {'APP_USER': 'app_user', 'CRUD_USER': 'crud_user', 'QUERY_USER': 'query_user',
          'DDL_USER': 'ddl_user', 'MIGRATION_USER': 'migration_user'}
ACCOUNT_USES = {
    'APP_USER': '로그인, 사용자·권한 관리 및 감사 이력 조회',
    'CRUD_USER': '업무 데이터 조회, 등록, 수정, 삭제 및 파일 등록',
    'QUERY_USER': 'SQL Query 읽기 전용 조회',
    'DDL_USER': '업무 테이블 생성, 등록 및 구조 변경',
    'MIGRATION_USER': 'Flyway 시스템 테이블 설치 및 구조 변경',
}
APPLICATION = ('APP_PASSWORD', 'CRUD_PASSWORD', 'QUERY_PASSWORD', 'DDL_PASSWORD', 'MIGRATION_PASSWORD')
GROUPS = {'application': APPLICATION, 'postgres': ('POSTGRES_PASSWORD', *APPLICATION),
          'mysql': ('MYSQL_ROOT_PASSWORD', *APPLICATION)}
ROLE_FIELDS = {key.replace('_USER', '_ROLE') for key in LOGINS}
RUNTIME_USERS = tuple(key for key in LOGINS if key != 'MIGRATION_USER')
RUNTIME_FIELDS = set(RUNTIME_USERS) | {key.replace('_USER', '_PASSWORD') for key in RUNTIME_USERS}
ENDPOINT_FIELDS = {'DB_HOST', 'DB_PORT', 'DB_NAME'}
POOL_FIELDS = {'DB_POOL_SIZE': 1, 'DB_CONNECTION_TIMEOUT_MS': 250}
CONNECTION_OPTIONS = {'DB_SSL_ENABLED', *POOL_FIELDS}
NATIVE_SETTINGS = 'native.properties'
ENDPOINT = 'spring.flyway.url'
ASSIGNMENT = re.compile(r'^[ \t]*(?:export[ \t]+)?([A-Z_]+)[ \t]*=(.*)$')
KEYS = ROOT / '.keys'
VAULT = ROOT / '.vault'
IM_KEY = 'im-secrets/IM_SETTINGS_KEY'
IM_TARGET = '/run/secrets/IM_SETTINGS_KEY'
IM_MOUNT = f'./{IM_KEY}:{IM_TARGET}:ro,z'
IM_FINGERPRINT = '.vault/im-key.sha256'
WAS_ADDITIONS = {
    'EXCEL_UNCOMPRESSED_LIMIT': '16MB',
    'GRID_INITIAL_ROWS': '500', 'CACHE_ENABLED': 'true',
    'CACHE_METADATA_TTL': '600', 'CACHE_DATA_TTL': '60', 'CACHE_MAX_SIZE_MB': '256',
}
WAS_DEFAULTS = {
    'APP_BIND': '0.0.0.0', 'APP_PORT': '8080', 'ADMIN_USERNAME': 'admin',
    'GRID_LIMIT': '3000', 'QUERY_LIMIT': '10000', 'QUERY_TIMEOUT': '10',
    'QUERY_CONCURRENCY': '3', 'EXCEL_FILE_LIMIT': '4MB',
    'EXCEL_REQUEST_LIMIT': '5MB', 'EXCEL_ROW_LIMIT': '10000',
    **WAS_ADDITIONS,
}
WAS_ENTRIES = {key: key + ': ${' + key + ':-' + default + '}' for key, default in WAS_ADDITIONS.items()}
EXCEL_LIMIT_ENTRY = WAS_ENTRIES['EXCEL_UNCOMPRESSED_LIMIT']


def run(args, data=None):
    result = subprocess.run(args, cwd=ROOT, input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if result.returncode:
        raise ValueError(f'{args[0]} failed ({result.returncode}). Check images, keys and files.')
    return result.stdout


def ensure_image(tag, image_id, platform, archive=None, reuse=True):
    expected = image_id.replace('sha256:', '', 1) + ' ' + platform
    inspect = ['podman', 'image', 'inspect', '--format', '{{.Id}} {{.Os}}/{{.Architecture}}', tag]
    if reuse:
        result = subprocess.run(inspect, text=True, capture_output=True)
        if result.returncode == 0 and result.stdout.strip().replace('sha256:', '', 1) == expected:
            return False
    if archive is None:
        raise ValueError('Load the packaged OCI image: ' + tag)
    print(f'{tag} 이미지를 불러옵니다.', flush=True)
    subprocess.run(['podman', 'load', '-i', str(archive)], check=True)
    if run(inspect).decode().strip().replace('sha256:', '', 1) != expected:
        raise ValueError('Loaded image does not match the archive manifest: ' + tag)
    return True


def images(groups, engine, install=False):
    manifest = ROOT / 'IMAGES.txt'
    if not manifest.exists() and groups == ['application'] and (ROOT / 'pom.xml').is_file():
        version = ET.parse(ROOT / 'pom.xml').getroot().findtext('{*}version')
        image = 'localhost/applcontainer:' + version
        run(['podman', 'image', 'inspect', image])
        return image
    records = [line.split() for line in manifest.read_text().splitlines() if line.startswith('localhost/')]
    if (ROOT / 'deployment-engine').exists():
        selected = [('applcontainer' if group == 'application' else 'applcontainer-' + engine)
                    for group in groups]
        records = [r for r in records if r[0].split(':')[0].split('/')[-1] in selected]
    if len(records) != len(groups):
        raise ValueError('Check IMAGES.txt')
    for name, expected, platform in records:
        service = 'application' if name.startswith('localhost/applcontainer:') else engine
        archive = ROOT / 'archives' / (service + '.oci.tar') if install else None
        ensure_image(name, expected, platform, archive)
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


def env_path(root):
    path = root / 'env.properties'
    legacy = root / '.env'
    return legacy if not path.exists() and legacy.is_file() else path


def read_settings(keys=None, root=None):
    settings = env_path(root or ROOT)
    if keys is None:
        keys = {*LOGINS, *GROUPS['postgres'], 'MYSQL_ROOT_PASSWORD', 'ADMIN_PASSWORD'}
    values = {}
    for line in settings.read_text().splitlines():
        match = ASSIGNMENT.match(line)
        if not match:
            continue
        key, value = match.groups()
        if key not in keys:
            continue
        if key in values:
            raise ValueError('Duplicate ' + key)
        if value.startswith(("'", '"')) or '$' in value or ' #' in value:
            # Use the same dotenv parser as podman-compose for imported v0.1 values.
            try:
                from dotenv import dotenv_values
            except ImportError as exc:
                raise ValueError('Use the Python environment of podman-compose to import quoted settings.') from exc
            value = dotenv_values(settings).get(key)
            if value and ('\n' in value or '\r' in value):
                raise ValueError('Use a single-line credential for ' + key)
        values[key] = value
    return values


def with_im_mount(compose):
    # Older packages used the same application vault. Keep operator-provided secrets intact.
    if re.search(r'(?m)^[^#\n]*' + IM_TARGET, compose) or re.search(r'(?m)^\s*(?:-\s*)?IM_SETTINGS_KEY\s*[:=]', compose):
        return compose
    anchor = r'(?m)^([ \t]*- +)\./\.vault/application:/run/appl-vault:ro,z[ \t]*$'
    return re.sub(anchor, lambda m: m[0] + '\n' + m[1] + IM_MOUNT, compose, count=1)


def with_was_settings(compose):
    # Older upgrade scripts retain the installed compose.yaml. Extend the packaged WAS environment once.
    compose = with_im_mount(compose)
    present = set(re.findall(r'(?m)^[ \t]*(?:-[ \t]*)?([A-Z_]+)[ \t]*[:=]', compose))
    if 'EXCEL_UNCOMPRESSED_LIMIT' not in present:
        anchor = r'(?m)^([ \t]+)EXCEL_ROW_LIMIT:[ \t]*\$\{EXCEL_ROW_LIMIT:-10000\}[ \t]*$'
        compose = re.sub(anchor, lambda m: m[0] + '\n' + m[1] + EXCEL_LIMIT_ENTRY, compose, count=1)
    missing = [entry for key, entry in WAS_ENTRIES.items()
               if key != 'EXCEL_UNCOMPRESSED_LIMIT' and key not in present]
    if missing:
        anchor = r'(?m)^([ \t]+)GRID_LIMIT:[ \t]*\$\{GRID_LIMIT:-3000\}[ \t]*$'
        compose = re.sub(anchor, lambda m: m[0] + ''.join('\n' + m[1] + entry for entry in missing),
                         compose, count=1)
    return compose


def prepare_im_key(root, compose, check=False):
    # Called under the vault lock. A lost key must never silently replace a working one.
    path = root / IM_KEY
    marker = root / IM_FINGERPRINT
    if f'./{IM_KEY}:{IM_TARGET}:' not in compose:
        if marker.exists():
            raise ValueError(f'compose.yaml에서 WAS의 {IM_KEY} 연결을 확인하세요.')
        return
    if path.parent.is_symlink() or path.is_symlink() or marker.is_symlink():
        raise ValueError(f'{IM_KEY}와 키 확인 파일에 심볼릭 링크를 사용할 수 없습니다.')
    if path.exists() and (not path.is_file() or path.stat().st_nlink != 1):
        raise ValueError(f'{IM_KEY}에 일반 파일을 사용하세요.')
    if path.exists():
        encoded = path.read_bytes().strip()
    elif marker.exists():
        raise ValueError(f'{IM_KEY}가 없습니다. 기존 설치에서 사용하던 키 파일을 복원하세요.')
    else:
        # Accept a previously supplied key on first use without putting it in container arguments.
        value = os.environ.get('IM_SETTINGS_KEY')
        if not value and env_path(root).is_file():
            value = read_settings({'IM_SETTINGS_KEY'}, root).get('IM_SETTINGS_KEY')
        if not value and check:
            return
        encoded = value.strip().encode() if value else base64.b64encode(secrets.token_bytes(32))
    try:
        # Java also accepts an unpadded final Base64 group.
        key = base64.b64decode(encoded + (b'=' if len(encoded) == 43 else b''), validate=True)
    except ValueError:
        key = b''
    if len(encoded) not in (43, 44) or len(key) != 32:
        raise ValueError(f'{IM_KEY}는 32바이트를 Base64로 인코딩한 값이어야 합니다. 기존 키를 확인하세요.')
    fingerprint = hashlib.sha256(key).hexdigest().encode()
    if marker.exists() and marker.read_bytes() != fingerprint:
        raise ValueError(f'{IM_KEY}가 변경됐습니다. 기존 설치에서 사용하던 키 파일을 복원하세요.')
    if check:
        return
    path.parent.mkdir(mode=0o700, exist_ok=True)
    path.parent.chmod(0o700)
    if not path.exists():
        with tempfile.NamedTemporaryFile(dir=path.parent) as tmp:
            tmp.write(encoded + b'\n')
            tmp.flush()
            os.fsync(tmp.fileno())
            os.link(tmp.name, path)
    # Only the individual file is mounted, read-only, for the non-root WAS UID.
    path.chmod(0o444)
    if not marker.exists():
        atomic(marker, fingerprint)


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


def encrypt(image,group,values):
    raw=b''.join(key.encode()+b'='+base64.b64encode(value.encode())+b'\n' for key,value in values.items())
    encrypted=openssl(image,group,['cms','-encrypt','-binary','-aes-256-gcm','-outform','DER','/key/public.pem'],raw)
    if decrypt(image,group,encrypted) != raw:
        raise ValueError('Credential verification failed')
    return encrypted


def seal(image,group,path,values):
    atomic(path,encrypt(image,group,values),0o444)


def decrypt(image,group,data):
    return openssl(image,group,['cms','-decrypt','-binary','-inform','DER','-inkey','/key/private.pem'],data)


def account_names(supplied, engine):
    values = {}
    for key, default in LOGINS.items():
        name = supplied.get(key)
        if not name and sys.stdin.isatty():
            name = getpass.getpass(key + ' (Enter for standard account): ')
        values[key] = name or default
    check_names(values, engine)
    return values


def runtime_groups(values):
    groups = {}
    for key in RUNTIME_USERS:
        groups.setdefault(values[key], []).append(key)
    return groups


def check_names(values, engine):
    limit = 32 if engine == 'mysql' else 63
    keys = RUNTIME_USERS if NATIVE_SETTINGS in values else LOGINS
    names = [values[key] for key in keys]
    if NATIVE_SETTINGS in values:
        for group in runtime_groups(values).values():
            if len({values[key.replace('_USER', '_PASSWORD')] for key in group}) != 1:
                raise ValueError('Conflicting passwords for a shared DB account')
    elif len(set(names)) != len(names):
        raise ValueError('Use distinct DB accounts for Flyway installations')
    if any(
            not name.strip() or not name.isprintable() or
            (len(name) if engine == 'mysql' else len(name.encode('utf-8'))) > limit for name in names):
        raise ValueError('Use valid DB account names')


def remove_was_settings(verified):
    path = env_path(ROOT)
    lines = path.read_text().splitlines(keepends=True)
    fields = {*LOGINS, *APPLICATION}
    supplied = read_settings()
    if any(supplied.get(key) and supplied[key] != verified.get(key) for key in fields):
        raise ValueError('Existing WAS login settings differ from the encrypted WAS credentials')
    retained = []
    for line in lines:
        match = ASSIGNMENT.match(line)
        if not match or match[1] not in fields:
            retained.append(line)
    if retained != lines:
        atomic(path, ''.join(retained).encode())


def initialize(image,groups,upgrade,project,engine):
    volume = project + ('_mysql_database' if 'mysql' in groups else '_database')
    if ('postgres' in groups or 'mysql' in groups) and not upgrade:
        status = subprocess.run(['podman','volume','exists',volume]).returncode
        if status == 0:
            raise ValueError('Existing database volume. Check the project name and original installation settings.')
        if status != 1 or any((VAULT/group/'secrets.cms').exists() for group in groups):
            raise ValueError('Cannot confirm a fresh installation. Check Podman, the database volume and .vault.')
    supplied=read_settings()
    values = {}
    if 'application' in groups:
        if len(groups) > 1 and not upgrade and not (ROOT/'db-site/application.properties').exists():
            values = {key: supplied.get(key) or default for key, default in LOGINS.items()}
            check_names(values, engine)
        else:
            values = account_names(supplied, engine)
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
        ports = None
        if len(groups) > 1 and (ROOT / 'deployment-target').is_file() and sys.stdin.isatty():
            web = prompt_port('웹 접속 포트', 'APP_PORT', read_settings({'APP_PORT'}).get('APP_PORT', '8080'))
            db = prompt_port('내부 DB 포트', 'DB_PORT', check_full_properties(engine))
            ports = web, db
        admin=supplied.get('ADMIN_PASSWORD') or getpass.getpass('메인 관리자 비밀번호: ')
        if not admin:
            raise ValueError('Initial administrator password is required')
        if ports:
            save_port(env_path(ROOT), 'APP_PORT', ports[0])
            save_port(ROOT / 'db.properties', 'DB_PORT', ports[1])
    for group in groups:
        prepare_key(image,group)
        directory=VAULT / group
        directory.mkdir(mode=0o755,exist_ok=True)
        directory.chmod(0o755)
        fields = (*APPLICATION, *LOGINS) if group == 'application' else GROUPS[group]
        seal(image,group,directory/'secrets.cms',{key:values[key] for key in fields})
    if not upgrade and 'application' in groups:
        seal(image,'application',VAULT/'application'/'bootstrap.cms',{'ADMIN_PASSWORD':admin})
    atomic(VAULT/'ready',('\n'.join(groups)+'\n').encode())


def connection_option(key, value):
    if key == 'DB_SSL_ENABLED':
        if value.lower() not in ('true', 'false'):
            raise ValueError('DB_SSL_ENABLED must be true or false')
        return value.lower()
    if not re.fullmatch(r'[0-9]{1,10}', value) or not POOL_FIELDS[key] <= int(value) <= 2147483647:
        raise ValueError(f'Invalid {key} (minimum {POOL_FIELDS[key]})')
    return str(int(value))


def jdbc_url(engine, host, port, database, ssl_enabled=True):
    # Construct a URL from endpoint fields; TLS options cannot be overridden by the hostname.
    if ':' in host:
        host = '[' + str(ipaddress.IPv6Address(host)) + ']'
    elif not re.fullmatch(r'[A-Za-z0-9.-]{1,253}',host):
        raise ValueError('Invalid DB host')
    if not port.isdecimal() or not 1 <= int(port) <= 65535:
        raise ValueError('Invalid DB port')
    if not re.fullmatch(r'[A-Za-z0-9_-]{1,63}',database) and not (engine=='mysql' and not database):
        raise ValueError('Invalid database name')
    if not ssl_enabled:
        if engine == 'postgres':
            return f'jdbc:postgresql://{host}:{port}/{database}?sslmode=disable'
        # A fresh caching_sha2_password login needs the server RSA key without TLS.
        return f'jdbc:mysql://{host}:{port}/{database}?sslMode=DISABLED&allowPublicKeyRetrieval=true'
    if engine=='postgres':
        return f'jdbc:postgresql://{host}:{port}/{database}?sslmode=verify-full&sslrootcert=/etc/appl-tls/ca.pem'
    return (f'jdbc:mysql://{host}:{port}/{database}?sslMode=VERIFY_IDENTITY'
            '&trustCertificateKeyStoreUrl=file:/etc/appl-tls/ca.jks&trustCertificateKeyStoreType=JKS'
            '&fallbackToSystemTrustStore=false')


def read_vault(image, group):
    raw = decrypt(image, group, (VAULT/group/'secrets.cms').read_bytes())
    values = {}
    for line in raw.splitlines():
        key, encoded = line.split(b'=', 1)
        key = key.decode()
        if key in values:
            raise ValueError('Duplicate credential field')
        values[key] = base64.b64decode(encoded, validate=True).decode()
    return values


SCHEMAS = ('table_data', 'hr_data', 'log_data', 'policy_data')


def schema_mapping(engine, supplied):
    mapping = supplied.copy()
    single = mapping.pop('DB_SCHEMA', '')
    if single:
        for key in SCHEMAS:
            if mapping.get(key, key) not in (key, single):
                raise ValueError('Conflicting DB_SCHEMA and ' + key)
            mapping[key] = single
    unique = {mapping.get(key, key).lower() for key in SCHEMAS}
    if len(unique) != len(SCHEMAS) and len({mapping.get(key, key) for key in SCHEMAS}) != 1:
        raise ValueError('Use one shared schema or distinct schema names')
    return mapping


def full_properties(engine, root=None):
    postgres = engine == 'postgres'
    template = ((root or ROOT) / 'db.properties.example').read_text(encoding='utf8')
    _, marker, tables = template.partition('DB_SCHEMA=\n')
    if not marker:
        raise ValueError('Check DB_SCHEMA in db.properties.example')
    accounts = '\n\n'.join(f'# {ACCOUNT_USES[key]}\n{key}=@vault\n{key.replace("_USER", "_PASSWORD")}=@vault'
                             for key in LOGINS)
    return f"""# FULL 설치용 DB 설정
# DB_PORT와 연결 풀을 변경할 수 있습니다. 웹 접속 포트는 env.properties의 APP_PORT입니다.

# DB 접속 주소 (컨테이너 내부 전용, 호스트에 공개하지 않음)
DB_HOST={engine}
DB_PORT={5432 if postgres else 3306}

# 접속할 데이터베이스 이름 (MySQL은 기본 DB를 지정하지 않습니다.)
DB_NAME={'applcontainer' if postgres else ''}

# JDBC 연결 모드
DB_SSL_MODE={'prefer' if postgres else 'REQUIRED'}

# 연결 풀
DB_POOL_SIZE=8
DB_CONNECTION_TIMEOUT_MS=10000

# DB 접속 계정 (최초 기동 시 생성하고 암호화합니다.)
{accounts}

# 스키마 이름 (기본 구성은 네 개로 분리합니다.)
DB_SCHEMA=
{tables}"""


def check_port(key, value):
    if not re.fullmatch(r'[1-9][0-9]{0,4}', value) or int(value) > 65535:
        raise ValueError(f'{key}에는 1~65535 사이의 포트 번호를 입력하세요.')


def prompt_port(label, key, default):
    while True:
        value = input(f'{label} [{default}]: ').strip() or default
        try:
            check_port(key, value)
            return value
        except ValueError as error:
            print(error, file=sys.stderr)


def save_port(path, key, port):
    original = path.read_text()
    setting = f'{key}={port}'
    updated, count = re.subn(r'(?m)^[ \t]*(?:export[ \t]+)?' + key + r'[ \t]*=.*$', setting, original)
    if not count:
        updated = original.rstrip('\n') + '\n' + setting + '\n'
    if updated != original:
        atomic(path, updated.encode())


def check_full_properties(engine):
    path = ROOT / 'db.properties'
    if path.is_symlink() or not path.is_file():
        raise ValueError('FULL 설치 방식으로 다시 선택해 db.properties를 생성하세요.')
    expected = dict(line.split('=', 1) for line in full_properties(engine).splitlines()
                    if line and not line.startswith('#'))
    for number, line in enumerate(path.read_text(encoding='utf8').splitlines(), 1):
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        key, sep, value = line.partition('=')
        if not sep or key not in expected:
            raise ValueError(f'Check db.properties line {number}')
        default = expected.pop(key)
        if key == 'DB_PORT':
            check_port(key, value)
            port = value
        elif key in POOL_FIELDS:
            connection_option(key, value)
        elif value != default:
            raise ValueError(f'FULL 설치에서 {key} 항목은 자동으로 설정됩니다. 기본값을 확인하세요.')
    if expected:
        raise ValueError('Missing setting in db.properties: ' + next(iter(expected)))
    return port


def default_names():
    defaults = {key: key for key in LOGINS.values()}
    template = ROOT / 'db.properties.example'
    for line in template.read_text(encoding='utf8').splitlines():
        key, sep, value = line.partition('=')
        if sep and re.fullmatch('[a-z_]+', key):
            defaults[key] = value
    return defaults


def objects_by_dba(engine, mapping, seen):
    value = mapping.pop('DB_OBJECTS_BY_DBA', 'false').lower()
    if value not in ('true', 'false'):
        raise ValueError('DB_OBJECTS_BY_DBA must be true or false')
    if value == 'false':
        return False
    if engine != 'mysql' or not mapping.get('DB_SCHEMA'):
        raise ValueError('DB_OBJECTS_BY_DBA requires MySQL Application and DB_SCHEMA')
    if set(RUNTIME_USERS) <= seen and not seen & {'MIGRATION_USER', 'MIGRATION_PASSWORD', *ROLE_FIELDS}:
        return True
    if 'APP_USER' not in seen or seen & ({*LOGINS, *APPLICATION, *ROLE_FIELDS} - {'APP_USER', 'APP_PASSWORD'}):
        raise ValueError('Specify all four WAS logins or only APP_USER for the original DBA configuration.')
    return True


def was_managed(engine, mapping, dba):
    value = mapping.pop('DB_USE_TRIGGERS', 'true').lower()
    if value not in ('true', 'false'):
        raise ValueError('DB_USE_TRIGGERS must be true or false')
    if value == 'false' and (engine != 'mysql' or not mapping.get('DB_SCHEMA') or dba):
        raise ValueError('DB_USE_TRIGGERS=false requires MySQL Application, DB_SCHEMA and DB_OBJECTS_BY_DBA=false')
    return value == 'false'


def native_mapping(engine, mapping, dba=False):
    mapping = mapping.copy()
    was = was_managed(engine, mapping, dba)
    mapping = schema_mapping(engine, mapping)
    defaults = {k: v for k, v in default_names().items() if k not in LOGINS.values()}
    if mapping.keys() - defaults.keys():
        raise ValueError('Unknown mapping in db.properties')
    names = {**defaults, **mapping}
    reserved = {'init_system_data', 'init_table_data', 'information_schema', 'public', 'mysql', 'sys', 'performance_schema'}
    for key, name in names.items():
        if (not re.fullmatch(r'[A-Za-z][A-Za-z0-9_]{0,62}', name)
                or name.lower().startswith(('pg_', 'appl_work_', 'appl_saved_'))
                or (key in SCHEMAS and name.lower() in reserved)):
            raise ValueError('Invalid identifier for ' + key)
    tables = names.keys() - set(SCHEMAS)
    if len({names[key].lower() for key in tables}) != len(tables):
        raise ValueError('Duplicate DB table mapping')
    settings = {'appl.db.existing': 'true', 'spring.flyway.enabled': 'false', 'appl.db.engine': engine}
    if dba:
        settings['appl.db.objects-by-dba'] = 'true'
    if was:
        settings['appl.db.use-triggers'] = 'false'
    for key, value in sorted(mapping.items()):
        settings[f'appl.db.names[{key}]'] = value
    return ''.join(f'{key}={value}\n' for key, value in settings.items())


def native_values(text, engine, previous):
    values = previous.copy()
    mapping, address, options, seen, sanitized = {}, {}, {}, set(), []
    entered = set()
    if ENDPOINT in previous:
        endpoint = urlsplit(previous[ENDPOINT][len('jdbc:'):])
        address = {'DB_HOST': endpoint.hostname, 'DB_PORT': str(endpoint.port), 'DB_NAME': endpoint.path[1:]}
    for number, line in enumerate(text.splitlines(keepends=True), 1):
        if not line.strip() or line.lstrip().startswith('#'):
            sanitized.append(line)
            continue
        match = re.fullmatch(r'\s*([a-zA-Z_]+)\s*=(.*)', line.rstrip('\r\n'))
        if not match or match[1] in seen:
            raise ValueError(f'Invalid or duplicate setting at db.properties line {number}')
        key, value = match.groups()
        seen.add(key)
        if key in CONNECTION_OPTIONS:
            options[key] = connection_option(key, value.strip())
            sanitized.append(line)
        elif key in RUNTIME_FIELDS | ENDPOINT_FIELDS | {'CRUD_ROLE', 'QUERY_ROLE'}:
            target = address if key in ENDPOINT_FIELDS else values
            if key.endswith('_PASSWORD') and not value:
                # An explicitly blank field can inherit a password for the same login.
                target.pop(key, None)
            elif value == '@vault':
                if key not in target:
                    raise ValueError('No stored value for ' + key)
            else:
                if not value and key not in ('DB_NAME', 'DB_PORT'):
                    raise ValueError('Missing value for ' + key)
                target[key] = value
                entered.add(key)
            sanitized.append(key + '=@vault\n')
        else:
            mapping[key] = value.strip()
            sanitized.append(line)
    dba = objects_by_dba(engine, mapping, seen)
    if dba and not set(RUNTIME_USERS) <= seen:
        if 'APP_PASSWORD' not in seen or not values.get('APP_PASSWORD'):
            raise ValueError('Missing DB password for APP_USER')
        # Keep the encrypted runtime format. Never carry a previous DDL or migration login over.
        values = {key: val for key, val in values.items() if key in ('APP_USER', 'APP_PASSWORD', ENDPOINT)}
        for key in RUNTIME_USERS:
            values[key] = values['APP_USER']
            values[key.replace('_USER', '_PASSWORD')] = values['APP_PASSWORD']
    elif 'appl.db.objects-by-dba=true\n' in previous.get(NATIVE_SETTINGS, '') and not set(RUNTIME_USERS) <= seen:
        raise ValueError('Check DB_OBJECTS_BY_DBA or specify all four WAS login names')
    if dba and address.get('DB_NAME') not in ('', None, mapping['DB_SCHEMA']):
        raise ValueError('Set DB_NAME to DB_SCHEMA or leave it empty')
    if not set(RUNTIME_USERS).issubset(values):
        raise ValueError('Missing DB account in db.properties')
    for group in runtime_groups(values).values():
        fields = {key.replace('_USER', '_PASSWORD') for key in group}
        passwords = {values[key] for key in (fields & entered or fields & values.keys())}
        if not passwords:
            raise ValueError('Missing DB password for ' + group[0])
        if len(passwords) != 1:
            raise ValueError('Conflicting DB passwords for ' + ', '.join(group))
        values.update(dict.fromkeys(fields, passwords.pop()))
    if address or 'DB_SSL_ENABLED' in options:
        if not address.get('DB_HOST'):
            raise ValueError('DB_HOST is required')
        port = address.get('DB_PORT') or ('5432' if engine == 'postgres' else '3306')
        values[ENDPOINT] = jdbc_url(engine, address['DB_HOST'], port, address.get('DB_NAME', ''),
                                    options.get('DB_SSL_ENABLED', 'true') == 'true')
    values[NATIVE_SETTINGS] = native_mapping(engine, mapping, dba)
    for key in POOL_FIELDS:
        if key in options:
            values[NATIVE_SETTINGS] += f'{key}={options[key]}\n'
    check_names(values, engine)
    return values, ''.join(sanitized)


def initial_admin_password(image, engine, values):
    # Before Compose starts there is no WAS to exec into. Only pass the APP login on stdin.
    tls_dir = os.environ.get('DB_TLS_DIR') or read_settings({'DB_TLS_DIR'}).get('DB_TLS_DIR') or 'db/tls'
    tls = ROOT / tls_dir
    if not tls.is_dir() or ':' in str(tls):
        raise ValueError('DB 인증서 디렉터리(db/tls 또는 DB_TLS_DIR)를 확인하세요.')
    command = ['podman', 'run', '--rm', '--pull=never', '-i', '--cap-drop=all',
               '-v', f'{ROOT}/scripts:/opt/appl-scripts:ro,z', '-v', f'{tls}:/etc/appl-tls:ro,z',
               '--entrypoint', 'timeout', image, '-k', '2s', '60s', 'java', '-Xmx64m',
               '-XX:TieredStopAtLevel=1', '-cp', '/opt/application/app.jar',
               '/opt/appl-scripts/WasDbProbe.java', engine, 'admin-state']
    payload = b''.join(base64.b64encode(values[key].encode()) + b'\n'
                       for key in (ENDPOINT, 'APP_USER', 'APP_PASSWORD', NATIVE_SETTINGS))
    try:
        result = subprocess.run(command, input=payload, stdout=subprocess.PIPE,
                                stderr=subprocess.DEVNULL, timeout=75)
    except subprocess.TimeoutExpired:
        raise ValueError('사용자 테이블 조회 시간이 초과됐습니다. DB 연결을 확인하세요.') from None
    if result.returncode in (124, 137):
        raise ValueError('사용자 테이블 조회 시간이 초과됐습니다. DB 연결을 확인하세요.')
    if result.returncode == 21:
        raise ValueError('DB 인증에 실패했습니다. APP_USER와 APP_PASSWORD를 확인하세요.')
    if result.returncode:
        raise ValueError('사용자 테이블을 조회할 수 없습니다. DB 연결과 TLS, 테이블 매핑 및 APP_USER 권한을 확인하세요.')
    state = result.stdout.strip()
    if state == b'ready':
        return None
    if state == b'missing':
        raise ValueError('기존 사용자가 있지만 메인 관리자가 없습니다. 대상 DB와 사용자 테이블, main_admin 값을 확인하세요.')
    if state != b'empty':
        raise ValueError('사용자 테이블 상태를 확인할 수 없습니다.')
    if not sys.stdin.isatty():
        raise ValueError('사용자 테이블이 비어 있습니다. 터미널에서 ./scripts/start.sh를 실행하세요.')
    print('사용자 테이블이 비어 있습니다. 메인 관리자 계정을 생성합니다.')
    with warnings.catch_warnings():
        warnings.simplefilter('error', getpass.GetPassWarning)
        password = getpass.getpass('메인 관리자 비밀번호: ')
        if not 1 <= len(password.encode()) <= 72:
            raise ValueError('비밀번호는 1~72바이트로 입력하세요.')
        if password != getpass.getpass('비밀번호 확인: '):
            raise ValueError('비밀번호가 일치하지 않습니다.')
    return password


def apply_file(image, engine, test_project=None, startup=False):
    path = ROOT/'db.properties'
    if path.is_symlink() or not path.is_file():
        raise ValueError('Expected a regular db.properties file')
    path.chmod(0o600)
    if env_path(ROOT).is_file() and any(read_settings().values()):
        raise ValueError(f'Remove login names and passwords from {env_path(ROOT).name} before using db.properties')
    original = path.read_bytes()
    directory = VAULT/'application'
    vault = directory/'secrets.cms'
    previous = read_vault(image, 'application') if vault.exists() else {}
    values, sanitized = native_values(original.decode('utf8'), engine, previous)
    if ENDPOINT not in values:
        raise ValueError('Set DB_HOST in db.properties before connecting')
    if test_project:
        groups = runtime_groups(values)
        for login, group in groups.items():
            test_was_login(image, engine, test_project, login, values[group[0].replace('_USER', '_PASSWORD')],
                           values.get(ENDPOINT, '').encode())
        print(f'DB 접속 테스트 성공 ({len(groups)}개 계정). 저장하지 않았습니다. db.properties 입력값은 그대로입니다.')
        return
    password = initial_admin_password(image, engine, values) if startup else None
    encrypted = None
    if values != previous:
        prepare_key(image, 'application')
        directory.mkdir(exist_ok=True)
        directory.chmod(0o755)
        encrypted = encrypt(image, 'application', values)
    if path.read_bytes() != original:
        raise ValueError('db.properties was edited during processing. Run again.')
    initial = directory/'native-admin.cms'
    if startup:
        # Never carry an earlier failed bootstrap over to a different DB.
        initial.unlink(missing_ok=True)
    if encrypted is not None:
        atomic(vault, encrypted, 0o444)
    if original != sanitized.encode():
        atomic(path, sanitized.encode())
    if not (VAULT/'ready').exists():
        atomic(VAULT/'ready', b'application\n')
    if password is not None:
        seal(image, 'application', initial, {'ADMIN_PASSWORD': password})


def verify(image,groups,engine,upgrade=False,was_accounts=False):
    if not (VAULT/'ready').exists(): raise ValueError('Initialize credentials first')
    was = None
    for group in groups:
        values = read_vault(image, group)
        keys = values.keys()
        if group == 'application':
            if keys == set(APPLICATION):
                if not (upgrade or was_accounts):
                    raise ValueError('Run credentials.py was-accounts to encrypt the existing WAS login names')
                supplied = read_settings()
                if any(supplied.get(key) and supplied[key] != values[key] for key in APPLICATION):
                    raise ValueError('Existing WAS passwords differ from the encrypted WAS credentials')
                if was_accounts and not sys.stdin.isatty() and not all(supplied.get(k) for k in LOGINS):
                    raise ValueError('Use a terminal to enter the existing DB login names')
                values.update(account_names(supplied, engine))
                seal(image, group, VAULT/group/'secrets.cms', values)
            if NATIVE_SETTINGS in values:
                allowed = {*APPLICATION, *LOGINS, *ROLE_FIELDS, NATIVE_SETTINGS, ENDPOINT}
                if not RUNTIME_FIELDS.issubset(keys) or keys - allowed:
                    raise ValueError('Invalid runtime DB settings')
            elif keys - ROLE_FIELDS != {*APPLICATION, *LOGINS}:
                raise ValueError('Invalid WAS credential set')
            check_names(values, engine)
            was = values
            continue
        if upgrade and group in ('postgres','mysql') and keys == {*GROUPS[group], 'BACKUP_PASSWORD'}:
            seal(image,group,VAULT/group/'secrets.cms',{key:values[key] for key in GROUPS[group]})
            keys = set(GROUPS[group])
        if keys!=set(GROUPS[group]): raise ValueError('Invalid credential set: '+group)
    initial=VAULT/'application'/'bootstrap.cms'
    if initial.exists(): decrypt(image,'application',initial.read_bytes())
    connection = VAULT/'application'/'connection.cms'
    if was is not None and ENDPOINT not in was and connection.exists():
        decrypt(image,'application',connection.read_bytes())
    return was


def test_was_login(image, engine, project, username, password, endpoint=b''):
    container = running_container(project, 'application')
    mount = run(['podman','inspect','--format',
                 '{{range .Mounts}}{{if eq .Destination "/run/appl-vault"}}{{.Source}}{{end}}{{end}}',
                 container]).decode().strip()
    if not mount or Path(mount).resolve() != (VAULT/'application').resolve():
        raise ValueError('The running WAS uses a different credential directory. Check --project.')
    connection = VAULT/'application'/'connection.cms'
    if not endpoint and connection.exists():
        raw = decrypt(image, 'application', connection.read_bytes()).splitlines()
        if len(raw) != 1 or not raw[0].startswith(b'spring.flyway.url='):
            raise ValueError('Invalid encrypted WAS endpoint')
        endpoint = base64.b64decode(raw[0].split(b'=', 1)[1], validate=True)
        if not endpoint:
            raise ValueError('Empty encrypted WAS endpoint')
    payload = b''.join(base64.b64encode(value) + b'\n' for value in
                       (endpoint, username.encode(), password.encode()))
    command = ['podman','exec','-i',container,'timeout','-k','2s','20s','java','-Xmx64m',
               '-cp','/opt/application/app.jar','/opt/appl-scripts/WasDbProbe.java',engine]
    try:
        result = subprocess.run(command, input=payload, stdout=subprocess.DEVNULL,
                                stderr=subprocess.DEVNULL, timeout=25)
    except subprocess.TimeoutExpired:
        raise ValueError('DB connection test timed out. Nothing was saved.') from None
    if result.returncode in (124, 137):
        raise ValueError('DB connection test timed out. Nothing was saved.')
    if result.returncode == 21:
        raise ValueError('DB authentication failed. Nothing was saved.')
    if result.returncode:
        raise ValueError('DB connection test failed. Check the WAS, JDBC endpoint, TLS and probe file. Nothing was saved.')


def update_was_account(image, engine, account, current, project, test_only=False):
    if 'appl.db.objects-by-dba=true\n' in current.get(NATIVE_SETTINGS, ''):
        raise ValueError('DB_OBJECTS_BY_DBA 환경에서는 db.properties에서 접속 계정을 변경하세요.')
    if not sys.stdin.isatty():
        raise ValueError('Run update-was-account in an interactive terminal')
    user = account.upper() + '_USER'
    password = account.upper() + '_PASSWORD'
    role = account.upper() + '_ROLE'
    if account == 'migration' and NATIVE_SETTINGS in current:
        raise ValueError('Existing database mode does not use a migration account')
    updated = current.copy()
    # Fail closed if getpass cannot turn off terminal echo.
    with warnings.catch_warnings():
        warnings.simplefilter('error', getpass.GetPassWarning)
        login = getpass.getpass('New account name (Enter to keep): ')
        if login and login != current[user]:
            updated[user] = login
            if NATIVE_SETTINGS not in current:
                check_names(updated, engine)
            # Keep the original role for grants and Flyway checksums.
            updated.setdefault(role, current[user])
        secret = getpass.getpass('New password (Enter to keep): ')
        if secret and secret != current[password]:
            if secret != getpass.getpass('Confirm new password: '):
                raise ValueError('Passwords do not match. Nothing was saved.')
            updated[password] = secret
            if NATIVE_SETTINGS in current and updated[user] == current[user]:
                group = runtime_groups(current)[current[user]]
                if len(group) > 1 and not test_only:
                    print('저장하면 비밀번호가 함께 변경되는 항목은 ' + ', '.join(group) + '입니다.')
                for key in group:
                    updated[key.replace('_USER', '_PASSWORD')] = secret
    check_names(updated, engine)
    action = '' if test_only else input('Enter=접속 테스트, 저장=테스트 없이 저장, 그 외=취소: ').strip()
    if not action:
        test_was_login(image, engine, project, updated[user], updated[password],
                       updated.get(ENDPOINT, '').encode())
        print('DB 접속 테스트 성공 (SELECT 1).')
        if test_only or updated == current:
            print('저장된 값은 그대로입니다.')
            return
        action = input('테스트한 값을 반영하려면 저장을 입력하세요 (Enter=종료): ').strip()
    if action == '저장' and updated != current:
        seal(image, 'application', VAULT/'application/secrets.cms', updated)
        print('WAS 접속 정보를 저장했습니다.')
    else:
        print('저장된 값은 그대로입니다.')


def running_container(project, service):
    for label in ('io.podman.compose.project', 'com.docker.compose.project'):
        ids = run(['podman','ps','-q','--filter',f'label={label}={project}',
                   '--filter','label=com.docker.compose.service='+service]).decode().split()
        if len(ids) == 1:
            return ids[0]
    raise ValueError('Expected one running container: ' + service)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action',choices=['apply-file','init','upgrade','check','finish','connection','was-accounts','update-was-account'])
    parser.add_argument('account', nargs='?', choices=[k.split('_')[0].lower() for k in LOGINS])
    parser.add_argument('--test-only', action='store_true', help='test the candidate login and exit without saving')
    parser.add_argument('--auto-admin', '--initial-admin', action='store_true',
                        help='check the user table and prompt only for an empty installation')
    parser.add_argument('--engine', choices=('postgres', 'mysql'), help='database for a source checkout')
    parser.add_argument('--external',action='store_true')
    parser.add_argument('--project',default=os.environ.get('COMPOSE_PROJECT_NAME','applcontainer'))
    args=parser.parse_args()
    if (args.action == 'update-was-account') != (args.account is not None):
        parser.error('Select one account for update-was-account only')
    if args.test_only and args.action not in ('update-was-account', 'apply-file'):
        parser.error('--test-only is for update-was-account or apply-file')
    if args.auto_admin and (args.action != 'apply-file' or args.test_only):
        parser.error('--auto-admin requires apply-file without --test-only')
    marker = ROOT / 'deployment-target'
    target = marker.read_text().strip() if marker.exists() else 'full'
    if target not in INSTALL_MODES or (args.external and (marker.exists() or not (ROOT/'pom.xml').is_file())):
        raise ValueError('Check deployment-target and installation directory')
    engine_file = ROOT / 'deployment-engine'
    if args.engine and (engine_file.exists() or not (ROOT/'pom.xml').is_file() or not args.external):
        raise ValueError('--engine is for an external DB from a source checkout')
    engine = engine_file.read_text().strip() if engine_file.exists() else (args.engine or 'postgres')
    if engine not in ('mysql','postgres'):
        raise ValueError('Select FULL or Application first')
    groups = ['application'] if target == 'application' or args.external else ['application', engine]
    install = marker.exists() and target == 'full' and args.action in ('init', 'check')
    if install:
        check_full_properties(engine)
        check_port('APP_PORT', read_settings({'APP_PORT'}).get('APP_PORT', '8080'))
    if marker.exists() and target == 'application' and args.action in ('init', 'connection'):
        raise ValueError('Application은 db.properties를 수정한 뒤 ./scripts/start.sh를 실행하세요.')
    if args.action == 'apply-file' and groups != ['application']:
        raise ValueError('db.properties is for an external DB on the WAS host')
    if args.action in ('was-accounts', 'update-was-account'):
        if not all(path.is_file() for path in (VAULT/'ready', VAULT/'application/secrets.cms',
                                               KEYS/'application/private.pem', KEYS/'application/public.pem')):
            raise ValueError('Existing WAS credential vault and private key required')
        groups = ['application']
    image = images(groups, engine, install=install)
    os.umask(0o077)
    for path in (KEYS,VAULT):
        path.mkdir(mode=0o700,exist_ok=True)
        path.chmod(0o700)
    with (VAULT/'.lock').open('a') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX)
        if args.action == 'apply-file':
            apply_file(image, engine, args.project if args.test_only else None, startup=args.auto_admin)
            if not args.test_only:
                print('DB 설정을 적용했습니다. 접속 정보는 WAS 암호문에 저장됩니다.')
            return
        if args.action in ('init','upgrade') and not (VAULT/'ready').exists():
            initialize(image,groups,args.action=='upgrade',args.project,engine)
        was = verify(image,groups,engine,args.action=='upgrade',args.action=='was-accounts')
        if marker.exists() and args.action == 'check':
            path = ROOT / 'compose.yaml'
            original = path.read_text()
            compose = with_was_settings(original)
            prepare_im_key(ROOT, compose)
            if compose != original:
                atomic(path, compose.encode(), path.stat().st_mode & 0o777)
        if 'application' in groups and args.action in ('init','upgrade','was-accounts'):
            remove_was_settings(was)
        if args.action == 'update-was-account':
            update_was_account(image, engine, args.account, was, args.project, args.test_only)
            return
        if args.action == 'connection':
            if groups != ['application']:
                raise ValueError('Set the external connection in the Application installation')
            if NATIVE_SETTINGS in was:
                raise ValueError('Edit db.properties and run apply-file to change the DB connection')
            host = input('DB host: ').strip()
            default_port = '5432' if engine=='postgres' else '3306'
            port = input(f'DB port [{default_port}]: ').strip() or default_port
            database = input('Database name (optional for MySQL): ').strip()
            enabled = connection_option('DB_SSL_ENABLED', input('DB_SSL_ENABLED [true]: ').strip() or 'true')
            url = jdbc_url(engine,host,port,database,enabled == 'true')
            seal(image, 'application', VAULT/'application'/'connection.cms', {ENDPOINT: url})
        if args.action == 'upgrade':
            atomic(VAULT/'ready',('\n'.join(groups)+'\n').encode())
        if args.action=='finish':
            cid = running_container(args.project, 'application')
            run(['podman','exec',cid,'curl','-fsS','http://127.0.0.1:8080/actuator/health/readiness'])
            path=env_path(ROOT)
            clean=[line for line in path.read_text().splitlines()
                   if not re.match(r'^(?:[A-Z_]+_PASSWORD=|(?:MYSQL_)?BACKUP_[A-Z_]+=)',line)]
            if clean != path.read_text().splitlines():
                atomic(path,('\n'.join(clean)+'\n').encode())
            (VAULT/'application'/'bootstrap.cms').unlink(missing_ok=True)
            (VAULT/'application'/'native-admin.cms').unlink(missing_ok=True)
    print('Credential '+args.action+' complete')


if __name__=='__main__':
    try: main()
    except (KeyboardInterrupt, EOFError): sys.exit('Cancelled')
    except getpass.GetPassWarning: sys.exit('A terminal with hidden input is required')
    except subprocess.CalledProcessError as error: sys.exit(error.returncode)
    except (OSError,ValueError) as error: sys.exit(str(error))
