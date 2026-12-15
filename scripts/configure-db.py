#!/usr/bin/env python3
"""Prepare application configuration, DBA bootstrap and Flyway SQL for a fresh installation."""
import argparse
import re
import tempfile
from pathlib import Path

from credentials import (ACCOUNT_USES, APPLICATION, CONNECTION_OPTIONS, ENDPOINT_FIELDS, LOGINS, RUNTIME_USERS,
                         SCHEMAS, connection_option, default_names, images, native_mapping, read_vault, schema_mapping)

ROOT = Path(__file__).resolve().parents[1]

ROLES = set(LOGINS.values())
DERIVED = {
    'row_permissions_table_id_user_id_fkey': ('row_permissions', '_table_id_user_id_fkey'),
    'table_registry_schema_name_check': ('table_registry', '_schema_name_check'),
    'update_undo_pkey': ('update_undo', '_pkey'),
}
RESERVED = {'public', 'init_system_data', 'init_table_data', 'mysql', 'sys', 'information_schema',
            'performance_schema', 'table_backups', 'table_backup_rows', 'root', 'postgres', 'app_backup', 'pg_catalog'}


def native_names(engine, path):
    # Read only names and connection options. Passwords never enter the SQL generator.
    supplied, seen, options = {}, set(), {}
    vault = None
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
                if path.resolve() != (ROOT / 'db.properties').resolve():
                    raise ValueError('Use the original WAS directory for @vault references')
                if vault is None:
                    vault = read_vault(images(['application'], engine), 'application')
                value = vault.get(key, '')
            key = LOGINS.get(key, key)
        else:
            value = value.strip()
        if key in supplied:
            raise ValueError('Duplicate DB name at line ' + str(number))
        supplied[key] = value
    for login in ('CRUD_USER', 'QUERY_USER'):
        role = supplied.pop(login.replace('_USER', '_ROLE'), None)
        if role is not None and role != supplied.get(LOGINS[login], LOGINS[login]):
            raise ValueError('Use matching login and grant targets for a new native installation')
    if seen.intersection(RUNTIME_USERS) and set(RUNTIME_USERS) - seen:
        raise ValueError('Specify all four WAS login names')
    return supplied, options.get('DB_SSL_ENABLED', 'true') == 'true'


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
ALTER ROLE query_user SET default_transaction_read_only = on;
ALTER ROLE query_user SET search_path = pg_catalog;""").replace('@schema@', schema)


def mysql_shared_grants(names, render, flyway=False):
    # Never give the DDL login schema-wide access to user or audit data.
    schema = names['table_data']
    ddl = render('ddl_user')
    blocked = ', '.join("'" + value.lower() + "'" for key, value in sorted(names.items())
                        if key not in ROLES and key not in SCHEMAS)
    permissions = 'CREATE,ALTER,DROP,INDEX,TRIGGER,SELECT,INSERT,UPDATE,DELETE'
    target = ddl.replace("'", "''")
    grant = f'GRANT LOCK TABLES,CREATE ON `{schema}`.* TO {ddl};'
    if flyway:
        grant += f" GRANT ALL ON `{schema}`.* TO {render('migration_user')} WITH GRANT OPTION;"
    if '_' in schema:
        escaped = grant.replace(schema + '`.*', schema.replace('_', r'\_') + '`.*')
        grant = f"""DELIMITER //
CREATE PROCEDURE `{schema}`.install_business_grants() SQL SECURITY INVOKER
BEGIN
    IF @@GLOBAL.partial_revokes THEN {grant}
    ELSE {escaped}
    END IF;
END//
DELIMITER ;
CALL `{schema}`.install_business_grants();
DROP PROCEDURE `{schema}`.install_business_grants;"""
    return f"""{grant}
DELIMITER //
CREATE PROCEDURE `{schema}`.appl_table_access(IN t varchar(64), IN remove_grant boolean)
SQL SECURITY DEFINER
BEGIN
    IF t IS NULL OR NOT REGEXP_LIKE(t, '^[A-Za-z_][A-Za-z0-9_]*$', 'c')
        OR LOWER(t) IN ({blocked}) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Invalid business table';
    END IF;
    IF remove_grant THEN
        SET @appl_access = CONCAT('REVOKE {permissions},GRANT OPTION ON `{schema}`.`', t, '` FROM {target}');
    ELSE
        SET @appl_access = CONCAT('GRANT {permissions} ON `{schema}`.`', t, '` TO {target} WITH GRANT OPTION');
    END IF;
    PREPARE appl_grant FROM @appl_access;
    EXECUTE appl_grant;
    DEALLOCATE PREPARE appl_grant;
END//
DELIMITER ;
GRANT EXECUTE ON PROCEDURE `{schema}`.appl_table_access TO {ddl};"""


def migration_sql(src, engine, names, render):
    text = src.read_text(encoding='utf8')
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


def native_guide(engine, names):
    guide = ROOT / 'docs/installation' / ('DBA-' + engine.upper() + '.txt')
    lines = ['설치할 스키마와 접속 계정', '']
    for key in SCHEMAS:
        lines.append(f'   {key}={names[key]}')
    lines.append('')
    for key in RUNTIME_USERS:
        lines.append(f'   {key}={names[LOGINS[key]]}    {ACCOUNT_USES[key]}')
    if engine == 'postgres':
        lines.append(f"   설치 객체 소유자    {names['migration_user']} (NOLOGIN)")
    return guide.read_text(encoding='utf8').rstrip() + '\n\n' + '\n'.join(lines) + '\n'


def native_sql(engine, names, inputs, render, bootstrap, ssl_enabled):
    # The selected DBA runs the migrations directly. No Flyway login or history is required.
    pg = engine == 'postgres'
    logins = [render(LOGINS[key]) for key in RUNTIME_USERS]
    accounts = list(dict.fromkeys(logins))
    if pg:
        roles = ['\\set ON_ERROR_STOP on', 'BEGIN;']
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
        install = ['\\set ON_ERROR_STOP on', 'BEGIN;', 'SET LOCAL search_path = pg_catalog;',
                   grants.replace(':"db"', ':"DBNAME"'), render('SET LOCAL ROLE migration_user;')]
    else:
        roles = ['-- Store the generated passwords securely. Do not log the client output.']
        requirement = 'SSL' if ssl_enabled else 'NONE'
        roles.extend(f'CREATE USER {account} IDENTIFIED BY RANDOM PASSWORD REQUIRE {requirement};'
                     for account in accounts)
        install = ['SET NAMES utf8mb4;']
        if single_schema(names):
            install.append(f'CREATE DATABASE IF NOT EXISTS `{names["table_data"]}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;')
        else:
            for key in ('policy_data', 'table_data', 'hr_data', 'log_data'):
                install.append(f'CREATE DATABASE `{names[key]}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;')
        grants = bootstrap.split("docker_process_sql <<'SQL'\n", 1)[1].split('\nSQL\n', 1)[0]
        # Database-level GRANT treats underscores as wildcards unless partial_revokes is enabled.
        schema = names['table_data']
        # Do not inherit grants for the migration account in a direct DBA installation.
        grants = '\n'.join(line for line in grants.splitlines() if not line.startswith('GRANT ALL ON '))
        if render('migration_user') in grants:
            raise ValueError('Unexpected grant to migration account')
        scope = ' ON ' + render('table_data.*') + ' '
        if single_schema(names):
            grants = mysql_shared_grants(names, render) + '\n' + grants[grants.index('CREATE FUNCTION '):]
        elif '_' in schema:
            scoped = [line for line in grants.splitlines() if scope in line]
            if len(scoped) != 2:
                raise ValueError('Check MySQL database grant templates')
            routine = f"`{names['policy_data']}`.install_business_grants"
            install.extend(['DELIMITER //', f'CREATE PROCEDURE {routine}() SQL SECURITY INVOKER',
                            'BEGIN', '  IF @@GLOBAL.partial_revokes THEN'])
            install.extend('    ' + line.replace(scope, f' ON `{schema}`.* ') for line in scoped)
            install.append('  ELSE')
            escaped = schema.replace('_', r'\_')
            install.extend('    ' + line.replace(scope, f' ON `{escaped}`.* ') for line in scoped)
            install.extend(['  END IF;', 'END//', 'DELIMITER ;', f'CALL {routine}();', f'DROP PROCEDURE {routine};'])
            grants = '\n'.join(line for line in grants.splitlines() if scope not in line)
        install.append(grants)
    placeholders = {'tables': 'table_data', 'users': 'hr_data', 'logs': 'log_data', 'policies': 'policy_data'}
    for src in inputs:
        # This upgrade only retires obsolete objects. Never touch unrelated roles on a fresh server.
        if pg and src.name == 'V7__retire_obsolete_objects.sql':
            continue
        text = migration_sql(src, engine, names, render)
        for marker, key in placeholders.items():
            text = text.replace('${' + marker + '}', names[key])
        if '${' in text:
            raise ValueError('Unresolved migration placeholder in ' + src.name)
        install.extend(['', '-- ' + src.name, text.rstrip()])
    if pg:
        if not single_schema(names):
            install.append('DROP SCHEMA init_system_data RESTRICT;')
        install.extend(['RESET ROLE;', 'COMMIT;'])
    checks = ['-- Confirm the installation before starting the WAS.']
    if pg:
        checks.append('\\set ON_ERROR_STOP on')
    for schema, tables in [
            ('hr_data', ['users', 'user_attributes', 'user_attribute_columns', 'eai_settings', 'im_settings']),
            ('policy_data',
             ['table_registry', 'table_permissions', 'row_permissions', 'row_edit_grants', 'attribute_mappings',
              'import_requests'] + ([] if pg else ['policy_lock'])),
            ('log_data', ['audit_log', 'update_undo', 'bulk_update_previews'])]:
        for table in tables:
            name = render(schema + '.' + table)
            checks.append(f"SELECT '{names[table]}' AS object_name, count(*) AS row_count FROM {name};")
    return {'01-accounts.sql': '\n'.join(roles) + '\n', '02-install.sql': '\n'.join(install) + '\n',
            '03-check.sql': '\n'.join(checks) + '\n'}


def configure(engine, path, output, target):
    if target not in ('native', 'application', 'dba'):
        raise ValueError('Choose the DBA SQL or WAS configuration to generate')
    native = target == 'native'
    defaults = default_names()
    supplied, ssl_enabled = native_names(engine, path)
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
        settings['appl.db.use-login-roles'] = 'true'
        settings['appl.db.engine'] = engine
        settings['appl.db.migrations'] = 'filesystem:/run/appl-private/migration'
        files['application.properties'] = ''.join(f'{key}={value}\n' for key, value in settings.items())
    else:
        init = ROOT / ('db/init/01-roles.sql' if engine == 'postgres' else 'db/mysql/01-bootstrap.sh')
        bootstrap = render(init.read_text())
        if not native and single_schema(names):
            if engine == 'postgres':
                bootstrap = bootstrap.split('REVOKE ALL ON DATABASE')[0] + postgres_shared_grants(names, render) + '\nCOMMIT;\n'
            else:
                bootstrap = (bootstrap[:bootstrap.index('GRANT ALL ON ')] +
                             mysql_shared_grants(names, render, flyway=True) + '\n' +
                             bootstrap[bootstrap.index('CREATE FUNCTION '):])
        if native:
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
        output = args.output or ROOT / ('db-site' if args.target == 'application' else 'db-dba')
        path = args.names or ROOT / 'db.properties'
        configure(args.engine, path, output, args.target)
        if args.target == 'native':
            print(f'{output}에 DBA 전달용 SQL과 실행 안내를 생성했습니다. 이 디렉터리만 DBA에게 전달하세요.')
    except (ValueError, OSError) as error:
        parser.exit(1, f'{error}\n')
