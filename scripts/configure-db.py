#!/usr/bin/env python3
"""Prepare application configuration, DBA bootstrap and Flyway SQL for a fresh installation."""
import argparse
import hashlib
import re
import secrets
import tempfile
from pathlib import Path

from credentials import (ACCOUNT_USES, APPLICATION, CONNECTION_OPTIONS, ENDPOINT_FIELDS, LOGINS, RUNTIME_USERS,
                         SCHEMAS, connection_option, default_names, images, native_mapping, objects_by_dba,
                         read_vault, schema_mapping, was_managed)

ROOT = Path(__file__).resolve().parents[1]

ROLES = set(LOGINS.values())
DERIVED = {
    'row_permissions_table_id_user_id_fkey': ('row_permissions', '_table_id_user_id_fkey'),
    'table_registry_schema_name_check': ('table_registry', '_schema_name_check'),
    'update_undo_pkey': ('update_undo', '_pkey'),
}
RESERVED = {'public', 'init_system_data', 'init_table_data', 'mysql', 'sys', 'information_schema',
            'performance_schema', 'table_backups', 'table_backup_rows', 'root', 'postgres', 'app_backup', 'pg_catalog'}


def native_names(engine, path, existing_accounts=False):
    # Read only names and connection options. Passwords never enter the SQL generator.
    supplied, seen, options = {}, set(), {}
    encrypted = {}
    for number, line in enumerate(path.read_text(encoding='utf8').splitlines(), 1):
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        match = re.fullmatch(r'\s*([a-zA-Z_]+)\s*=(.*)', line)
        if not match or match[1] in seen:
            raise ValueError(f'Invalid or duplicate setting at line {number}')
        key, value = match.groups()
        seen.add(key)
        if key in CONNECTION_OPTIONS:
            options[key] = connection_option(key, value.strip())
            continue
        if key in ENDPOINT_FIELDS or key in APPLICATION:
            continue
        if key in LOGINS or key in ('CRUD_ROLE', 'QUERY_ROLE'):
            if value == '@vault':
                encrypted[LOGINS.get(key, key)] = key
            key = LOGINS.get(key, key)
        else:
            value = value.strip()
        if key in supplied:
            raise ValueError('Duplicate DB name at line ' + str(number))
        supplied[key] = value
    dba = objects_by_dba(engine, supplied, seen)
    was = was_managed(engine, supplied, dba)
    if was and not existing_accounts:
        raise ValueError('Use --existing-accounts with DB_USE_TRIGGERS=false')
    if existing_accounts:
        if engine != 'mysql' or not supplied.get('DB_SCHEMA'):
            raise ValueError('--existing-accounts requires MySQL Application and DB_SCHEMA')
        if not dba and not set(RUNTIME_USERS) <= seen:
            raise ValueError('Specify all four WAS login names')
    if dba or existing_accounts:
        # Owner SQL contains no accounts. Preparing triggers must not require the WAS key.
        for key in RUNTIME_USERS:
            supplied.pop(LOGINS[key], None)
    elif encrypted:
        if path.resolve() != (ROOT / 'db.properties').resolve():
            raise ValueError('Use the original WAS directory for @vault references')
        vault = read_vault(images(['application'], engine), 'application')
        for key, login in encrypted.items():
            supplied[key] = vault.get(login, '')
    for login in ('CRUD_USER', 'QUERY_USER'):
        role = supplied.pop(login.replace('_USER', '_ROLE'), None)
        if role is not None and role != supplied.get(LOGINS[login], LOGINS[login]):
            raise ValueError('Use matching login and grant targets for a new native installation')
    if not dba and seen.intersection(RUNTIME_USERS) and set(RUNTIME_USERS) - seen:
        raise ValueError('Specify all four WAS login names')
    return supplied, options.get('DB_SSL_ENABLED', 'true') == 'true', dba, was


def single_schema(names):
    return names['table_data'] == names['hr_data']


def postgres_shared_grants(names, render):
    # The DBA may already own the target schema. No database-wide changes or staging schemas.
    schema = names['table_data']
    return render("""GRANT CONNECT ON DATABASE :"db" TO app_user, crud_user, query_user, ddl_user, migration_user;
DO $install$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_catalog.pg_namespace WHERE nspname='@schema@') THEN
        CREATE SCHEMA "@schema@" AUTHORIZATION migration_user;
    END IF;
END;
$install$;
GRANT USAGE, CREATE ON SCHEMA "@schema@" TO migration_user, ddl_user;
GRANT USAGE ON SCHEMA "@schema@" TO app_user, crud_user, query_user;
ALTER DEFAULT PRIVILEGES FOR ROLE ddl_user IN SCHEMA "@schema@"
    GRANT USAGE ON SEQUENCES TO crud_user;
ALTER DEFAULT PRIVILEGES FOR ROLE ddl_user IN SCHEMA "@schema@"
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO crud_user;
ALTER DEFAULT PRIVILEGES FOR ROLE ddl_user IN SCHEMA "@schema@"
    GRANT SELECT ON TABLES TO query_user;
ALTER ROLE query_user SET default_transaction_read_only = on;
ALTER ROLE query_user SET search_path = pg_catalog;""").replace('@schema@', schema)


# MySQL roles are set by the DBA at install time. The four WAS logins do not
# create or switch roles, and never receive GRANT OPTION.
MYSQL_ROLES = {
    'app_user': ('app_role', 'SELECT,INSERT,UPDATE,DELETE'),
    'crud_user': ('crud_role', 'SELECT,INSERT,UPDATE,DELETE,EXECUTE'),
    'query_user': ('query_role', 'SELECT,EXECUTE'),
    'ddl_user': ('ddl_role', 'SELECT,INSERT,UPDATE,DELETE,CREATE,ALTER,TRIGGER,EXECUTE'),
}


def mysql_shared_grants(names, render, flyway=False):
    schema = names['table_data']
    if {names[key].lower() for key in ROLES} & {role for role, _ in MYSQL_ROLES.values()}:
        raise ValueError('MySQL login and ROLE names must be distinct')
    memberships = {}
    grants = []
    for account, (role, privileges) in MYSQL_ROLES.items():
        principal = f"'{role}'@'%'"
        memberships.setdefault(render(account), []).append(principal)
        grants.append(f'GRANT {privileges} ON `{schema}`.* TO {principal};')
    if flyway:
        grants.append(f"GRANT SELECT,INSERT,UPDATE,DELETE,CREATE,ALTER,DROP,INDEX,TRIGGER,REFERENCES "
                      f"ON `{schema}`.* TO {render('migration_user')};")
    if '_' in schema:
        escaped = schema.replace('_', r'\_')
        lines = ['DELIMITER //', f'CREATE PROCEDURE `{schema}`.install_business_grants() SQL SECURITY INVOKER',
                 'BEGIN', '  IF @@GLOBAL.partial_revokes THEN']
        lines.extend('    ' + line for line in grants)
        lines.append('  ELSE')
        lines.extend('    ' + line.replace(f'`{schema}`.*', f'`{escaped}`.*') for line in grants)
        lines.extend(['  END IF;', 'END//', 'DELIMITER ;', f'CALL `{schema}`.install_business_grants();',
                      f'DROP PROCEDURE `{schema}`.install_business_grants;'])
    else:
        lines = grants
    # Never reuse a server-wide role silently. Existing sites review the names with their DBA.
    lines.insert(0, 'CREATE ROLE ' + ', '.join(f"'{r}'@'%'" for r, _ in MYSQL_ROLES.values()) + ';')
    lines.insert(0, '-- 기존 ROLE을 사용하는 경우 아래 이름과 기본 ROLE 목록을 DBA가 먼저 확인하세요.')
    for account, roles in memberships.items():
        group = ', '.join(roles)
        lines.extend([f'GRANT {group} TO {account};', f'SET DEFAULT ROLE {group} TO {account};'])
    return '\n'.join(lines)


def migration_sql(src, engine, names, render):
    text = src.read_text(encoding='utf8')
    if engine == 'mysql' and single_schema(names):
        # The DBA has already installed the schema roles, including for future tables.
        text = re.sub(r'^GRANT [^;]+;[ \t]*$', '', text, flags=re.MULTILINE)
    if engine == 'postgres' and single_schema(names):
        if src.name.startswith('V3__'):
            # Install directly into the final namespace instead of moving the V1 objects.
            text = text[text.index('ALTER TABLE "${tables}".row_permissions DROP CONSTRAINT'):]
            text = text.replace('ALTER FUNCTION init_system_data.register_table(text,bigint) SET SCHEMA "${tables}";', '')
            text = text.replace('GRANT USAGE ON SCHEMA "${users}","${logs}"', 'GRANT USAGE ON SCHEMA "${users}"')
        if src.name.startswith('V1__'):
            text = text.replace('GRANT USAGE ON ALL SEQUENCES IN SCHEMA init_system_data TO app_user;', '')
        text = text.replace('init_system_data.', '"${tables}".').replace('SCHEMA init_system_data ', 'SCHEMA "${tables}" ')
    return render(text)


# Notes are added only to the DBA handoff, after rendering all site-specific identifiers.
INSTALL_NOTES = {
    'system_tables': '사용자, 관리 대상 테이블, 조회·행 권한 및 감사 이력의 기본 구조를 만듭니다.',
    'failed_operations': '테이블 등록 전에 실패한 작업도 대상 이름으로 감사 이력에 기록할 수 있게 합니다.',
    'users_and_policies': '메인 관리자 보호, 사용자 속성, 권한 매핑, 중복 등록 방지와 정책 잠금을 구성합니다.',
    'row_edit_grants': '특정 행의 편집 권한을 저장하고 행 삭제나 기본 키 변경 시 권한을 정리할 함수를 만듭니다.',
    'user_attribute_columns': '사용자 속성 이름과 표시 순서를 관리할 테이블을 만듭니다.',
    'table_edit_mode': '테이블별 편집 권한 판정 방식을 속성 매핑 또는 행 지정으로 구분합니다.',
    'policy_schema': '권한 테이블과 함수를 업무 스키마에서 권한 스키마로 옮기고 함수 내부 참조를 갱신합니다.',
    'platform': '사용자, 권한, 감사 테이블과 권한 검증에 필요한 잠금 테이블을 만듭니다.',
    'application_grants': '사용자 관리, 데이터 처리, 테이블 관리에 필요한 시스템 객체 권한을 계정별로 부여합니다.',
    'policy_fence': '사용자와 속성 변경 시 잠금 행을 선점하는 트리거를 만들고 메인 관리자 삭제와 강등을 막습니다.',
    'update_undo': '수정 전 값과 변경 여부를 확인할 정보를 저장해 한 행의 수정을 되돌릴 수 있게 합니다.',
    'history_management': '같은 작업의 감사 이력을 찾는 인덱스를 만듭니다.',
    'bulk_update_previews': '일괄 수정 전에 확인한 대상과 실행 시점의 데이터를 비교할 정보를 저장합니다.',
    'bulk_update_undo': '한 작업에서 여러 행의 되돌리기 정보를 구분할 수 있도록 기본 키를 확장합니다.',
    'user_integrations': '사용자 연동 컬럼과 EAI·IM 설정 테이블을 만듭니다. 초기 설정은 04에서 적재합니다.',
    'required_employee_number': '사용자 속성 목록에 사번이 없을 때만 추가합니다.',
}

CHECK_NOTES = {
    'users': '웹 로그인 계정입니다. WAS 최초 기동 전에는 0행이어도 정상입니다.',
    'user_attributes': '사용자별 속성 값입니다. 사용자 동기화 전에는 비어 있을 수 있습니다.',
    'user_attribute_columns': '기본 속성은 사번, 이름, 팀 3개입니다. 행 수만으로 속성 이름은 검증되지 않습니다.',
    'eai_settings': '로그인 연동 설정입니다. 연동 사용 여부와 관계없이 id=1이 필요합니다.',
    'im_settings': '사용자 동기화 설정과 실행 상태입니다. 예약 실행을 꺼도 id=1이 필요합니다.',
    'table_registry': '관리 대상으로 등록한 업무 테이블 목록입니다.',
    'table_permissions': '사용자별 테이블 조회 권한입니다.',
    'row_permissions': '이전 행 권한을 보존합니다. 현재의 행 지정 권한은 별도로 관리합니다.',
    'row_edit_grants': '사용자에게 직접 부여한 행별 수정·삭제 권한입니다.',
    'attribute_mappings': '수정·삭제 권한을 확인할 사용자 속성과 업무 컬럼의 연결 정보입니다.',
    'import_requests': '파일 일괄 등록 요청의 중복 처리를 방지하는 기록입니다.',
    'policy_lock': '로그인 후 권한 확인과 정책 변경을 조율하는 잠금 행입니다. id=1이 필요합니다.',
    'audit_log': '데이터와 관리 설정의 변경 이력입니다.',
    'update_undo': '수정 전 값과 되돌리기 검증 정보입니다.',
    'bulk_update_previews': '일괄 수정 실행 전에 확인한 대상 정보입니다.',
}


def native_guide(engine, names):
    # 운영 스크립트만 갱신한 기존 설치에는 이전 경로에 DBA 안내가 남아 있습니다.
    docs = ROOT / 'docs/guide' if (ROOT / 'docs/guide').is_dir() else ROOT / 'docs'
    guide = docs / 'installation' / ('DBA-' + engine.upper() + '.txt')
    layout = '단일 구성' if single_schema(names) else '분리 구성'
    lines = [f'이번 설치 대상 | {layout}', '']
    if len({names[LOGINS[key]] for key in RUNTIME_USERS}) < len(RUNTIME_USERS):
        lines.extend(['   여러 용도에 같은 계정을 지정했습니다. 해당 계정에 각 용도의 권한이 합쳐집니다.', ''])
    for key in SCHEMAS:
        lines.append(f'   {key}={names[key]}')
    lines.append('')
    for key in RUNTIME_USERS:
        lines.append(f'   {key}={names[LOGINS[key]]}    {ACCOUNT_USES[key]}')
    if engine == 'mysql' and single_schema(names):
        lines.extend(['', '   단일 스키마 | 기본 ROLE 예시 (DBA가 실제 ROLE 이름과 호스트를 확인합니다.)'])
        for account, (role, privileges) in MYSQL_ROLES.items():
            lines.append(f'   {names[account]} ← {role}    {privileges}')
    if engine == 'postgres':
        lines.append(f"   설치 객체 소유자    {names['migration_user']} (NOLOGIN)")
    lines.extend(['', '   필수 초기 행 확인 대상 (id=1)'])
    required = [('hr_data', 'eai_settings'), ('hr_data', 'im_settings')]
    if engine == 'mysql':
        required.append(('policy_data', 'policy_lock'))
    for schema, table in required:
        lines.append(f'   {table}={names[schema]}.{names[table]}')
    title, body = guide.read_text(encoding='utf8').split('\n', 1)
    return title + '\n\n' + '\n'.join(lines) + '\n' + body


# Only group the bundled Flyway templates. Keep routine bodies intact, including their DML.
NATIVE_PARTS = re.compile(
    r'^DELIMITER //.*?^DELIMITER ;|\$\$.*?\$\$|^(?:GRANT |INSERT INTO |UPDATE |REVOKE ALL ON ")'
    r'[^;]*;', re.MULTILINE | re.DOTALL)


def native_parts(src, engine, names, render):
    # Split before rendering: an object's final schema may differ from its creation schema.
    source = migration_sql(src, engine, names, lambda sql: sql)
    section = src.stem.split('__', 1)[1]
    grants, seeds = [], []
    pg = engine == 'postgres'

    def separate(match):
        statement = match[0]
        if statement.startswith(('DELIMITER', '$$')):
            return statement
        if statement.startswith('INSERT INTO '):
            # Fresh installs have no existing employees or missing attribute keys to backfill.
            if section != 'required_employee_number' and not statement.startswith('INSERT INTO "${users}".user_attribute_columns\nSELECT'):
                seeds.append(statement)
        elif statement.startswith('UPDATE '):
            if not pg or section not in ('users_and_policies', 'table_edit_mode'):
                raise ValueError('Review initial data in ' + src.name)
            # These upgrade-only updates have no target rows in a fresh schema.
        else:
            if pg:
                if section == 'system_tables' and not single_schema(names):
                    if 'ON SCHEMA init_system_data' in statement:
                        return ''
                    if 'ALL SEQUENCES IN SCHEMA init_system_data' in statement:
                        statement = statement.replace('init_system_data', '"${users}", "${policies}", "${logs}"')
                    else:
                        target = 'users' if 'init_system_data.users' in statement else (
                            'logs' if 'init_system_data.audit_log' in statement else 'policies')
                        statement = statement.replace('init_system_data.', '"${' + target + '}".')
                statement = statement.replace('"${tables}".', '"${policies}".')
            grants.append(statement)
        return ''

    objects = NATIVE_PARTS.sub(separate, source)

    def resolve(sql):
        sql = render(sql)
        for marker, key in [('tables', 'table_data'), ('users', 'hr_data'), ('logs', 'log_data'), ('policies', 'policy_data')]:
            sql = sql.replace('${' + marker + '}', names[key])
        if '${' in sql:
            raise ValueError('Unresolved migration placeholder in ' + src.name)
        return sql.strip()

    return resolve(objects), resolve('\n'.join(grants)), resolve('\n'.join(seeds))


def managed_id_function(schema):
    # The schema owner can see its triggers without the global PROCESS privilege.
    # The pair must match the table's current single PK and installation token.
    return f"""DELIMITER //
CREATE FUNCTION `{schema}`.appl_managed_id(t varchar(64)) RETURNS bigint
 READS SQL DATA SQL SECURITY DEFINER
BEGIN
    DECLARE keys_found int;
    DECLARE key_tag varchar(16);
    DECLARE token varchar(13);
    DECLARE installed decimal(20,2);
    SELECT COUNT(*), LEFT(SHA2(MAX(column_name),256),16) INTO keys_found, key_tag
      FROM information_schema.key_column_usage
     WHERE table_schema='{schema}' AND BINARY table_name=BINARY t AND constraint_name='PRIMARY';
    IF keys_found=1 THEN
        SELECT IF(COUNT(*)=2 AND COUNT(DISTINCT event_manipulation)=2
                  AND COUNT(DISTINCT RIGHT(trigger_name,13))=1, MAX(RIGHT(trigger_name,13)), NULL),
               MAX(UNIX_TIMESTAMP(created))
          INTO token, installed FROM information_schema.triggers
         WHERE trigger_schema='{schema}' AND BINARY event_object_table=BINARY t AND action_timing='AFTER'
           AND event_manipulation IN ('DELETE','UPDATE')
           AND REGEXP_LIKE(trigger_name, CONCAT('^appl_',LOWER(event_manipulation),'_',key_tag,'_[0-9a-f]{{13}}$'),'c');
    ELSE
        SELECT IF(COUNT(*)=1, MAX(RIGHT(trigger_name,13)), NULL), MAX(UNIX_TIMESTAMP(created))
          INTO token, installed FROM information_schema.triggers
         WHERE trigger_schema='{schema}' AND BINARY event_object_table=BINARY t
           AND event_manipulation='UPDATE' AND action_timing='AFTER'
           AND REGEXP_LIKE(trigger_name,'^appl_read_[0-9a-f]{{13}}$','c');
    END IF;
    RETURN CAST(CONV(LEFT(SHA2(CONCAT(token,':',installed),256),13),16,10) AS UNSIGNED);
END//
DELIMITER ;"""


def business_sql(names, table, key):
    reserved = {v.lower() for k, v in names.items() if k not in ROLES and k not in SCHEMAS}
    if any(not re.fullmatch('[A-Za-z_][A-Za-z_0-9]{0,63}', v) for v in (table, key) if v is not None):
        raise ValueError('Check table and primary key identifiers')
    if table.lower() in reserved or table.lower().startswith(('appl_work_', 'appl_saved_')):
        raise ValueError('Expected a business table')
    schema = names['table_data']
    target = f'`{schema}`.`{table}`'
    # Never reuse a token after dropping or replacing a table.
    token = secrets.token_hex(7)[:13]
    start = f"""-- 객체 소유자가 {target} 생성 후 한 번 실행합니다. 재생성한 테이블에는 새 SQL을 발급합니다.
-- 마지막 결과의 relation_id가 NULL이면 등록하지 말고 PK와 트리거를 확인하세요.
DELIMITER //
"""
    end = f"""DELIMITER ;
SELECT `{schema}`.appl_managed_id('{table}') AS relation_id;
"""
    if key is None:
        # A marker tied to the table lifetime for tables without a single PK.
        return start + f"""CREATE TRIGGER `{schema}`.appl_read_{token} AFTER UPDATE ON {target}
FOR EACH ROW BEGIN END//
""" + end
    tag = hashlib.sha256(key.encode()).hexdigest()[:16] + '_' + token
    lookup = f"SELECT id FROM `{schema}`.`{names['table_registry']}` WHERE table_name='{table}'"
    clear = f"""DELETE FROM `{schema}`.`{names['row_edit_grants']}`
        WHERE table_id IN ({lookup}) AND db_key=CAST(OLD.`{key}` AS BINARY);"""
    for event in ('DELETE', 'UPDATE'):
        cleanup = clear if event == 'DELETE' else f"""IF NOT (BINARY OLD.`{key}` <=> BINARY NEW.`{key}`) THEN
        {clear}
    END IF;"""
        start += f"""CREATE TRIGGER `{schema}`.appl_{event.lower()}_{tag} AFTER {event} ON {target}
FOR EACH ROW
BEGIN
    {cleanup}
    DELETE FROM `{schema}`.`{names['update_undo']}`
     WHERE table_id IN ({lookup})
       AND row_stamp=IF((SELECT data_type FROM information_schema.columns
                          WHERE table_schema='{schema}' AND BINARY table_name=BINARY '{table}'
                            AND column_name='{key}')='timestamp',
                        SHA2(CAST(UNIX_TIMESTAMP(OLD.`{key}`) AS BINARY),256),
                        SHA2(CAST(OLD.`{key}` AS BINARY),256));
END//
"""
    return start + end


def native_sql(engine, names, inputs, render, bootstrap, ssl_enabled, dba=False, was=False):
    # The selected DBA runs the migrations directly. No Flyway login or history is required.
    pg = engine == 'postgres'
    logins = [render(LOGINS[key]) for key in RUNTIME_USERS]
    accounts = list(dict.fromkeys(logins))
    roles = [
        '-- 01-accounts.sql | WAS 접속 계정 준비',
        '-- 최초 설치용입니다. 기존 계정은 제외하고 필요한 계정만 생성합니다.',
        '-- 용도별 계정명은 README.txt에서 확인합니다. 웹 관리자 계정은 WAS가 생성합니다.',
        ('-- LOGIN 역할은 생성 후 psql에서 비밀번호를 지정합니다. NOLOGIN은 시스템 객체 소유자입니다.'
         if pg else '-- 새 비밀번호는 한 번만 출력됩니다. 결과를 로그에 남기지 말고 별도로 전달합니다.'),
        '',
    ]
    install = [
        '-- 02-create.sql | 스키마, 테이블, 인덱스, 함수 및 트리거 생성',
        '-- 01의 계정과 설치 대상을 확인한 뒤 실행합니다. 기존 설치에 다시 실행하지 않습니다.',
        ('-- psql로 대상 DB에 접속합니다. 오류가 나면 02는 중단되며 01에서 만든 역할은 남습니다.'
         if pg else '-- mysql 클라이언트에서 실행합니다. DDL은 중간에 커밋될 수 있으므로 첫 오류에서 중단합니다.'),
        '',
        '-- 설치 범위와 객체 생성에 필요한 사전 설정',
    ]
    access = [
        '-- 03-grant.sql | WAS 접속 계정별 권한 부여',
        '-- 02 완료 후 실행합니다. 실제 계정명과 대상 스키마를 README.txt와 대조합니다.',
    ]
    seed = [
        '-- 04-insert.sql | 최초 설치용 기본 데이터 적재',
        '-- 빈 시스템 테이블에 한 번만 실행합니다. 기존 설치에 일괄 재실행하지 않습니다.',
        '-- 초기 속성은 사번, 이름, 팀입니다. EAI와 IM을 사용하지 않아도 각각 id=1인 설정 행이 필요합니다.',
    ]
    if pg:
        for phase in (access, seed):
            phase.extend(['\\set ON_ERROR_STOP on', 'BEGIN;', 'SET LOCAL search_path = pg_catalog;'])
        roles.extend(['\\set ON_ERROR_STOP on', 'BEGIN;'])
        roles.extend(f'CREATE ROLE {account} LOGIN;' for account in accounts)
        roles.extend([render('CREATE ROLE migration_user NOLOGIN;'), 'COMMIT;'])
        # Use the connected database, never a database selected by the configuration file.
        grants = bootstrap[bootstrap.index('REVOKE ALL ON DATABASE'):].split('COMMIT;')[0]
        if single_schema(names):
            grants = postgres_shared_grants(names, render)
        if logins.count(render('query_user')) > 1:
            # Only the query pool may be read-only when its login also handles writes.
            grants = grants.replace(render('ALTER ROLE query_user SET default_transaction_read_only = on;'), '')
            grants = grants.replace(render('ALTER ROLE query_user SET search_path = pg_catalog;'), '')
        grants = grants.replace(render('ALTER ROLE query_user SET '),
                                render('ALTER ROLE query_user IN DATABASE :"DBNAME" SET '))
        install.extend(['\\set ON_ERROR_STOP on', 'BEGIN;', 'SET LOCAL search_path = pg_catalog;'])
        install.append('-- 전용 스키마에 직접 설치합니다. 기존 스키마가 있으면 비어 있는지 확인합니다.'
                       if single_schema(names) else '-- 대상 DB와 public 스키마의 PUBLIC 권한을 회수합니다. 전용 빈 DB인지 확인합니다.')
        owner = render('migration_user')
        access.append('-- DB 접속과 스키마 접근, 새 시퀀스의 기본 권한을 설정합니다.')
        if single_schema(names):
            before, block = grants.split('DO $install$', 1)
            block, after = block.split('$install$;', 1)
            install.append('DO $install$' + block + '$install$;')
            install.append(f'GRANT USAGE, CREATE ON SCHEMA "{names["table_data"]}" TO {owner};')
            grants = before + after.replace('TO ' + owner + ', ', 'TO ')
        else:
            # The owner must be able to create schemas and move objects into the DDL role's schema.
            prefix, runtime = grants.split('GRANT USAGE ON SCHEMA init_system_data', 1)
            for line in prefix.splitlines():
                if line.startswith('GRANT CONNECT'):
                    access.append(line.replace(':"db"', ':"DBNAME"'))
                else:
                    install.append(line.replace(':"db"', ':"DBNAME"'))
            grants = runtime[runtime.index('GRANT USAGE ON SCHEMA init_table_data'):]
            grants, setup = grants.split('GRANT CREATE ON DATABASE', 1)
            install.append('-- 설치 객체 소유자의 스키마 생성 및 이동 권한입니다.')
            install.append('GRANT CREATE ON DATABASE' + setup.replace(':"db"', ':"DBNAME"').rstrip())
            grants = grants.replace('init_table_data', '"' + names['table_data'] + '"')
        access.append(grants.replace(':"db"', ':"DBNAME"').strip())
        for phase in (install, access, seed):
            phase.append(render('SET LOCAL ROLE migration_user;'))
    else:
        requirement = 'SSL' if ssl_enabled else 'NONE'
        roles.extend(f'CREATE USER {account} IDENTIFIED BY RANDOM PASSWORD REQUIRE {requirement};'
                     for account in accounts)
        for phase in (install, access, seed):
            phase.append('SET NAMES utf8mb4;')
        seed.extend(['-- policy_lock의 id=1은 로그인 직후 권한 검증에도 필요합니다.', 'START TRANSACTION;'])
        if was:
            install.append('SET SESSION default_storage_engine=InnoDB;')
        else:
            install.append('-- 설치 계정이 관리 함수와 트리거의 DEFINER가 됩니다.')
        schema = names['table_data']
        if dba:
            if not was:
                install.append(managed_id_function(schema))
        elif single_schema(names):
            install.append(f'CREATE DATABASE IF NOT EXISTS `{names["table_data"]}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;')
        else:
            for key in ('policy_data', 'table_data', 'hr_data', 'log_data'):
                install.append(f'CREATE DATABASE `{names[key]}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;')
        grants = bootstrap.split("docker_process_sql <<'SQL'\n", 1)[1].split('\nSQL\n', 1)[0]
        # Database-level GRANT treats underscores as wildcards unless partial_revokes is enabled.
        # Do not inherit grants for the migration account in a direct DBA installation.
        grants = '\n'.join(line for line in grants.splitlines() if not line.startswith('GRANT ALL ON '))
        if render('migration_user') in grants:
            raise ValueError('Unexpected grant to migration account')
        business, routines = grants.split('CREATE FUNCTION ', 1)
        functions, execute = routines.split('GRANT EXECUTE ON FUNCTION ', 1)
        if dba:
            # Only retain the schema-local FK check. The InnoDB ID function needs PROCESS.
            _, functions = functions.split('CREATE FUNCTION ', 1)
        elif single_schema(names):
            access.append(mysql_shared_grants(names, render))
        elif '_' in schema:
            scope = ' ON ' + render('table_data.*') + ' '
            scoped = business.strip().splitlines()
            if len(scoped) != 3 or not all(scope in line for line in scoped):
                raise ValueError('Check MySQL database grant templates')
            routine = f"`{names['policy_data']}`.install_business_grants"
            access.extend(['-- DB 이름의 밑줄이 다른 DB까지 매칭되지 않도록 서버 설정에 맞춰 권한을 부여합니다.',
                           'DELIMITER //', f'CREATE PROCEDURE {routine}() SQL SECURITY INVOKER',
                           'BEGIN', '  IF @@GLOBAL.partial_revokes THEN'])
            access.extend('    ' + line.replace(scope, f' ON `{schema}`.* ') for line in scoped)
            access.append('  ELSE')
            escaped = schema.replace('_', r'\_')
            access.extend('    ' + line.replace(scope, f' ON `{escaped}`.* ') for line in scoped)
            access.extend(['  END IF;', 'END//', 'DELIMITER ;', f'CALL {routine}();', f'DROP PROCEDURE {routine};'])
        else:
            access.append(business.strip())
        if not was:
            install.append('CREATE FUNCTION ' + functions.rstrip())
        if not single_schema(names):
            access.append('GRANT EXECUTE ON FUNCTION ' + execute.rstrip())
    for src in inputs:
        if was and src.name == 'V3__policy_fence.sql':
            continue
        if pg and src.name == 'V7__retire_obsolete_objects.sql':
            continue
        objects, privileges, rows = native_parts(src, engine, names, render)
        section = src.stem.split('__', 1)[1]
        if objects:
            install.extend(['', '-- ' + src.name, '-- ' + INSTALL_NOTES[section], objects])
        if privileges and (pg or not single_schema(names)):
            access.extend(['', '-- ' + src.name, privileges])
        if rows:
            seed.extend(['', '-- ' + src.name, rows])
    if pg:
        if not single_schema(names):
            install.append('-- 객체 이동 후 비어 있는 설치용 스키마만 삭제합니다.')
            install.append('DROP SCHEMA init_system_data RESTRICT;')
        for phase in (install, access, seed):
            phase.extend(['RESET ROLE;', 'COMMIT;'])
    else:
        seed.append('COMMIT;')
    checks = [
        '-- 05-check.sql | 설치 결과 확인 (조회 전용)',
        '-- object_name은 실제 테이블 이름, row_count는 전체 행 수입니다. 업무 데이터와 계정 값은 출력하지 않습니다.',
        '-- required_id_1이 모두 OK인지 확인합니다. MISSING이면 04의 해당 INSERT와 실행 결과를 대조합니다.',
        '-- 조회 오류가 있으면 설치 대상과 권한을 확인합니다. 이 점검만으로 계정별 권한이나 트리거 동작은 확인할 수 없습니다.',
    ]
    if pg:
        checks.append('\\set ON_ERROR_STOP on')
    elif not was:
        checks.extend([
            '-- 웹에서 업무 테이블을 만들 때 트리거도 생성합니다. 두 값이 1, 0이면 DBA와 생성 정책을 확인하세요(MySQL 1419).',
            'SELECT @@GLOBAL.log_bin AS log_bin, @@GLOBAL.log_bin_trust_function_creators AS log_bin_trust_function_creators;',
        ])
    for schema, tables in [
            ('hr_data', ['users', 'user_attributes', 'user_attribute_columns', 'eai_settings', 'im_settings']),
            ('policy_data',
             ['table_registry', 'table_permissions', 'row_permissions', 'row_edit_grants', 'attribute_mappings',
              'import_requests'] + ([] if pg else ['policy_lock'])),
            ('log_data', ['audit_log', 'update_undo', 'bulk_update_previews'])]:
        for table in tables:
            name = render(schema + '.' + table)
            checks.extend(['', f'-- {table} | {CHECK_NOTES[table]}'])
            status = ''
            if table in ('eai_settings', 'im_settings', 'policy_lock'):
                status = ", CASE WHEN COUNT(CASE WHEN id=1 THEN 1 END)=1 THEN 'OK' ELSE 'MISSING' END AS required_id_1"
            checks.append(f"SELECT '{names[table]}' AS object_name, count(*) AS row_count{status} FROM {name};")
    if dba:
        install[0:2] = ['-- 기존 MySQL 스키마에 객체 소유자로 한 번만 실행합니다. 기존 객체와의 충돌을 먼저 확인하세요.']
    if dba and not was:
        checks.append(f"SELECT CURRENT_ROLE() AS active_roles, `{names['table_data']}`.appl_managed_id('') AS routine_check;")
    phases = {'02-create.sql': install, '04-insert.sql': seed, '05-check.sql': checks}
    if not dba:
        phases.update({'01-accounts.sql': roles, '03-grant.sql': access})
    return {file: '\n'.join(lines) + '\n' for file, lines in phases.items()}


def configure(engine, path, output, target, business_table=None, primary_key=None, existing_accounts=False):
    if target not in ('native', 'application', 'dba'):
        raise ValueError('Choose the DBA SQL or WAS configuration to generate')
    native = target == 'native'
    defaults = default_names()
    supplied, ssl_enabled, dba, was = native_names(engine, path, existing_accounts)
    if was and business_table is not None:
        raise ValueError('DB_USE_TRIGGERS=false does not use --business-table')
    if (dba or existing_accounts) and not native:
        raise ValueError('Preconfigured accounts require MySQL Application')
    if business_table is not None and not (dba or existing_accounts):
        raise ValueError('--business-table requires --existing-accounts or DB_OBJECTS_BY_DBA=true')
    if primary_key is not None and business_table is None:
        raise ValueError('--primary-key requires --business-table')
    supplied = schema_mapping(engine, supplied)
    native_mapping(engine, {k: v for k, v in supplied.items() if k not in ROLES})
    if supplied.keys() - defaults.keys():
        raise ValueError('Unknown database name setting')
    names = {**defaults, **supplied}
    shared = False
    if native:
        runtime = {LOGINS[key] for key in RUNTIME_USERS}
        logins = {names[key] for key in runtime}
        shared = len(logins) != len(runtime)
        if shared and not runtime.issubset(supplied):
            raise ValueError('Specify all four WAS login names to share a DB account')
        if names['migration_user'] in logins:
            raise ValueError('Keep the installation owner separate from WAS logins')
    elif len({names[key] for key in ROLES}) != len(ROLES):
        raise ValueError('Database accounts must be distinct')
    for key, value in names.items():
        if not native and key in ROLES and not re.fullmatch(r'[a-z][a-z0-9_]{0,62}', value):
            raise ValueError('Use lowercase role names for source Flyway templates: ' + key)
        if native and key in ROLES and not re.fullmatch(r'[a-zA-Z][a-zA-Z0-9_.-]{0,62}', value):
            raise ValueError('Invalid DB account for ' + key)
        if value.lower().startswith(('pg_', 'appl_work_', 'appl_saved_')) or value.lower() in RESERVED:
            raise ValueError(f'Reserved database name for {key}')
        if engine == 'mysql' and key in ROLES and len(value) > 32:
            raise ValueError(f'MySQL account name too long: {key}')
    identifiers = dict(names)
    for key, (table, suffix) in DERIVED.items():
        identifiers[key] = names[table] + suffix
        if engine == 'postgres' and len(identifiers[key]) > 63:
            raise ValueError(f'PostgreSQL constraint name too long for {table}')
    # Replace complete installation identifiers, including names checked inside stored functions.
    # Flyway schema placeholders are supplied separately. Never process credentials or user SQL.
    if target == 'application':
        identifiers.update({role: '@' + key + '@' for key, role in LOGINS.items()})
    if native:
        for role in ROLES:
            identifiers[role] = ('"' + names[role] + '"' if engine == 'postgres'
                                 else "'" + names[role] + "'@'%'")
    token = re.compile(r'\$\{\w+\}|\b[a-zA-Z_][a-zA-Z0-9_]*\b')

    role_pattern = '(?:' + '|'.join(map(re.escape, LOGINS.values())) + ')'
    recipients = re.compile(rf'\b(TO|FROM) ({role_pattern}(?:,\s*{role_pattern})+);')

    def distinct_recipients(match):
        roles = {}
        for key in match[2].split(','):
            key = key.strip()
            roles.setdefault(names[key], key)
        return match[1] + ' ' + ', '.join(roles.values()) + ';'

    def render(text):
        if shared:
            text = recipients.sub(distinct_recipients, text)
        def substitute(match):
            key = match[0]
            if key not in identifiers:
                return key
            value = identifiers[key]
            if key in ROLES or value == key:
                return value
            # Object names inside catalog comparisons and the shell catalog list are values.
            before = text[match.start() - 1:match.start()]
            if before == "'" or text.startswith('for name in ', text.rfind('\n', 0, match.start()) + 1):
                return value
            quote = '"' if engine == 'postgres' else '`'
            return quote + value + quote

        return token.sub(substitute, text)

    dialect = 'postgresql' if engine == 'postgres' else 'mysql'
    migrations = ROOT / 'src/main/resources/db/migration' / dialect
    if not migrations.is_dir():
        migrations = ROOT / 'db/migration' / dialect
    inputs = sorted(migrations.glob('V*__*.sql'), key=lambda src: int(src.name[1:].split('__', 1)[0]))
    if not inputs:
        raise ValueError('Migration templates missing')
    if engine == 'postgres' and single_schema(names):
        # The policy objects already share the only schema.
        inputs = [src for src in inputs if src.name != 'V14__policy_schema.sql']
    files = {}
    if target == 'application':
        for src in inputs:
            if single_schema(names) and src.name.startswith('V7__retire'):
                continue
            files[f'templates/{src.name}'] = migration_sql(src, engine, names, render)
        settings = {f'appl.db.names[{k}]': v for k, v in names.items() if k not in ROLES}
        settings['appl.db.engine'] = engine
        settings['appl.db.migrations'] = 'filesystem:/run/appl-private/migration'
        files['application.properties'] = ''.join(f'{key}={value}\n' for key, value in settings.items())
    else:
        init = ROOT / ('db/init/01-roles.sql' if engine == 'postgres' else 'db/mysql/01-bootstrap.sh')
        # Only the isolated FULL database grants DROP by default.
        bootstrap = render(init.read_text().replace(
            '-- DDL grants for an external database are supplied by configure-db.py.',
            'GRANT CREATE,ALTER,TRIGGER,SELECT,INSERT ON table_data.* TO ddl_user;'))
        if not native and single_schema(names):
            if engine == 'postgres':
                bootstrap = bootstrap.split('REVOKE ALL ON DATABASE')[0] + postgres_shared_grants(names, render) + '\nCOMMIT;\n'
            else:
                bootstrap = (bootstrap[:bootstrap.index('GRANT ALL ON ')] +
                             mysql_shared_grants(names, render, flyway=True) + '\n' +
                             bootstrap[bootstrap.index('CREATE FUNCTION '):bootstrap.index('GRANT EXECUTE ON FUNCTION ')] +
                             '\nSQL\n)\n')
        if business_table is not None:
            files = {'triggers.sql': business_sql(names, business_table, primary_key)}
        elif was:
            files = native_sql(engine, names, inputs, render, bootstrap, ssl_enabled, dba=True, was=True)
            files['README.txt'] = f"""ApplContainer | MySQL 단일 스키마, WAS에서만 변경

대상 스키마  {names['table_data']}

DB_USE_TRIGGERS=false로 처음 설치할 때 사용합니다. 기존 DB에 다시 실행하지 않습니다.
DBA가 준비한 전용 스키마에서 02-create.sql, 04-insert.sql을 순서대로 한 번씩 실행합니다.
최초 설치 시 시스템 테이블의 인덱스와 외래 키를 만들려면 INDEX와 REFERENCES도 필요합니다.
05-check.sql에서 required_id_1이 모두 OK인지 확인합니다. 별도 함수나 트리거는 생성하지 않습니다.
웹에서 테이블을 삭제할 경우에만 DDL_USER 또는 기본 ROLE에 해당 업무 테이블의 DROP 권한을 부여합니다.
WAS에서만 데이터를 변경합니다. 직접 DML이나 테이블 교체 시 행 권한과 되돌리기를 보호할 수 없습니다.
DDL 계정은 업무 테이블에 CREATE, ALTER, INSERT, SELECT가 필요합니다.
등록 정보와 권한 갱신, 감사 이력 저장 권한도 확인합니다. WAS는 기존 테이블에 ALTER를 직접 실행합니다.
작업이 중단되면 History Management에서 실제 구조와 등록 정보를 확인합니다.
CRUD 계정에는 행 권한과 되돌리기 기록을 정리할 권한도 필요합니다.
"""
        elif dba or existing_accounts:
            files = native_sql(engine, names, inputs, render, bootstrap, ssl_enabled, dba=True)
            files['README.txt'] = f"""ApplContainer | MySQL 객체 소유자 작업

대상 스키마  {names['table_data']}

기존 스키마와 계정 권한은 DBA가 관리합니다. 01과 03은 실행하지 않습니다.
권한은 직접 부여하거나 로그인 시 활성화되는 ROLE을 사용할 수 있습니다.
설치 전 동일 이름의 테이블·함수·트리거가 없는지 확인합니다.
SELECT @@GLOBAL.log_bin, @@GLOBAL.log_bin_trust_function_creators;
결과가 1, 0이면 함수와 트리거 생성이 제한될 수 있습니다(MySQL 1419).
최초 설치뿐 아니라 웹에서 업무 테이블을 생성·변경할 때도 트리거가 필요합니다.
객체 소유자로 02-create.sql, 04-insert.sql을 순서대로 한 번만 실행합니다.
05-check.sql로 id=1인 필수 행과 함수 실행 권한을 확인합니다.
routine_check는 존재하지 않는 테이블을 확인하므로 NULL이 정상입니다.
"""
            if not dba:
                files['README.txt'] += '웹 관리자는 Table Management에서 업무 테이블을 생성하고 구조를 변경할 수 있습니다.\n'
            files['README.txt'] += 'DB에서 직접 생성한 업무 테이블에는 해당 테이블용 triggers.sql을 적용합니다.\n'
        elif native:
            files = native_sql(engine, names, inputs, render, bootstrap, ssl_enabled)
            files['README.txt'] = native_guide(engine, names)
        elif engine == 'postgres':
            files[f'init/{init.name}'] = bootstrap
            files['dba/rebind.sql'] = render((ROOT / 'db/upgrade/rebind.sql').read_text())
        else:
            catalogs = dict.fromkeys(names[key] for key in ('policy_data', 'table_data', 'hr_data', 'log_data'))
            clause = 'IF NOT EXISTS ' if single_schema(names) else ''
            create = ''.join(f'CREATE DATABASE {clause}`{name}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;\n'
                             for name in catalogs)
            grants = bootstrap.split("docker_process_sql <<'SQL'\n",1)[1].split('\nSQL\n',1)[0]
            files['dba/mysql.sql'] = create + grants + '\n'
    if output.exists() and (not output.is_dir() or any(output.iterdir())):
        existing = {p.relative_to(output).as_posix() for p in output.rglob('*') if p.is_file()}
        if existing == files.keys() and all((output / k).read_text() == v for k, v in files.items()):
            return
        raise ValueError('Use a fresh output directory for a different database configuration')
    with tempfile.TemporaryDirectory(dir=output.parent) as work:
        stage = Path(work) / 'site'
        for relative, value in files.items():
            target = stage / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(value, encoding='utf8')
            target.chmod(0o600 if native else 0o644)
            target.parent.chmod(0o755)
        stage.chmod(0o700 if native else 0o755)
        stage.rename(output)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('engine', nargs='?', choices=['postgres', 'mysql'])
    parser.add_argument('--target', choices=['dba', 'application', 'native'], default='native')
    parser.add_argument('--names', type=Path)
    parser.add_argument('--output', type=Path)
    parser.add_argument('--existing-accounts', action='store_true', help='기존 MySQL 단일 스키마에서 계정과 권한 설정 SQL 생략')
    parser.add_argument('--business-table', help='MySQL DBA가 생성한 업무 테이블의 트리거 SQL 생성')
    parser.add_argument('--primary-key', help='단일 PK 컬럼명. PK가 없거나 복합 PK면 생략')
    args = parser.parse_args()
    try:
        if (ROOT / 'deployment-target').exists():
            if (ROOT / 'deployment-target').read_text().strip() != 'application':
                raise ValueError('FULL은 DB를 자동으로 설치합니다. DBA 전달용 SQL이 필요하지 않습니다.')
            selected = (ROOT / 'deployment-engine').read_text().strip()
            if selected not in ('postgres', 'mysql') or args.engine not in (None, selected):
                raise ValueError('선택한 DB 종류를 확인하세요.')
            args.engine = selected
        if not args.engine:
            raise ValueError('먼저 select-install.py로 DB와 설치 방식을 선택하세요.')
        if args.target != 'native' and not (ROOT / 'pom.xml').is_file():
            raise ValueError('Application 설치에서는 python3 scripts/configure-db.py를 실행하세요.')
        output = args.output or ROOT / ('db-site' if args.target == 'application' else 'db/dba')
        if args.business_table is not None and not args.output:
            output = ROOT / 'db' / ('dba-' + args.business_table)
        path = args.names or ROOT / 'db.properties'
        configure(args.engine, path, output, args.target, args.business_table, args.primary_key, args.existing_accounts)
        if args.business_table is not None:
            print(f'업무 테이블 생성 후 객체 소유자가 한 번 실행할 파일: {output / "triggers.sql"}')
        elif args.target == 'native':
            print(f'DBA 전달 폴더: {output}')
            print('최초 설치 시 이 폴더 전체와 대상 DB 이름을 DBA에게 전달하세요.')
            print('DBA가 README.txt에 따라 설치하고 05-check.sql 결과를 확인한 뒤 WAS를 기동하세요.')
            print('이미 설치된 DB를 점검할 때는 05-check.sql만 전달하세요.')
    except (ValueError, OSError) as error:
        parser.exit(1, f'{error}\n')
