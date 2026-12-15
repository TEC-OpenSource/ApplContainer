#!/usr/bin/env python3
"""Prepare application configuration, DBA bootstrap and Flyway SQL for a fresh installation."""
import argparse
import re
import tempfile
from pathlib import Path

from credentials import APPLICATION, ENDPOINT_FIELDS, LOGINS, RUNTIME_USERS, images, native_mapping, read_vault

ROOT = Path(__file__).resolve().parents[1]

ROLES = set(LOGINS.values())
DERIVED = {
    'row_permissions_table_id_user_id_fkey': ('row_permissions', '_table_id_user_id_fkey'),
    'table_registry_schema_name_check': ('table_registry', '_schema_name_check'),
    'update_undo_pkey': ('update_undo', '_pkey'),
}
RESERVED = {'public', 'app_meta', 'managed_data', 'mysql', 'sys', 'information_schema',
            'performance_schema', 'table_backups', 'table_backup_rows', 'root', 'postgres', 'app_backup', 'pg_catalog'}


def properties(path):
    values = {}
    for line in path.read_text(encoding='utf8').splitlines():
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        key, sep, value = line.partition('=')
        key, value = key.strip(), value.strip()
        if not sep or key in values or not re.fullmatch('[a-z][a-z0-9_]{0,62}', value):
            raise ValueError(f'Check identifier for {key} in {path.name}')
        values[key] = value
    return values


def native_names(engine, path):
    # Accept the WAS file before or after encryption, or a separate names-only DBA file.
    supplied, seen = {}, set()
    vault = None
    for number, line in enumerate(path.read_text(encoding='utf8').splitlines(), 1):
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        match = re.fullmatch(r'\s*([a-zA-Z_]+)\s*([:=])(.*)', line)
        if not match or match[1] in seen:
            raise ValueError(f'Invalid or duplicate setting at line {number}')
        key, sep, value = match.groups()
        seen.add(key)
        if key in ENDPOINT_FIELDS or key in APPLICATION:
            continue
        if key in LOGINS or key in ('CRUD_ROLE', 'QUERY_ROLE'):
            if sep != '=':
                raise ValueError('Use = for ' + key)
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
    native_mapping(engine, {k: v for k, v in supplied.items() if k not in ROLES and k != 'flyway_schema_history'})
    return supplied


def native_sql(engine, names, inputs, render, bootstrap):
    # The selected DBA runs the migrations directly. No Flyway login or history is required.
    pg = engine == 'postgres'
    logins = [render(LOGINS[key]) for key in RUNTIME_USERS]
    accounts = list(dict.fromkeys(logins))
    if pg:
        roles = ['\\set ON_ERROR_STOP on', 'BEGIN;']
        roles.extend(f'CREATE ROLE {account} LOGIN;' for account in accounts)
        roles.extend([render('CREATE ROLE app_migration NOLOGIN;'), 'COMMIT;'])
        # Use the connected database, never a database selected by the configuration file.
        grants = bootstrap[bootstrap.index('REVOKE ALL ON DATABASE'):].split('COMMIT;')[0]
        if logins.count(render('app_query')) > 1:
            # Only the query pool may be read-only when its login also handles writes.
            grants = grants.replace(render('ALTER ROLE app_query SET default_transaction_read_only = on;'), '')
        grants = grants.replace(render('ALTER ROLE app_query SET '),
                                render('ALTER ROLE app_query IN DATABASE :"DBNAME" SET '))
        install = ['\\set ON_ERROR_STOP on', 'BEGIN;', 'SET LOCAL search_path = pg_catalog;',
                   grants.replace(':"db"', ':"DBNAME"'), render('SET LOCAL ROLE app_migration;')]
    else:
        roles = ['-- Store the generated passwords securely. Do not log the client output.']
        roles.extend(f'CREATE USER {account} IDENTIFIED BY RANDOM PASSWORD REQUIRE SSL;' for account in accounts)
        install = ['SET NAMES utf8mb4;']
        for key in ('app_policy', 'table_data', 'hr_data', 'log_data'):
            install.append(f'CREATE DATABASE `{names[key]}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;')
        grants = bootstrap.split("docker_process_sql <<'SQL'\n", 1)[1].split('\nSQL\n', 1)[0]
        # Database-level GRANT treats underscores as wildcards unless partial_revokes is enabled.
        schema = names['table_data']
        # Do not inherit grants for the migration account in a direct DBA installation.
        grants = '\n'.join(line for line in grants.splitlines() if not line.startswith('GRANT ALL ON '))
        if render('app_migration') in grants:
            raise ValueError('Unexpected grant to migration account')
        scope = ' ON ' + schema + '.* '
        if '_' in schema:
            scoped = [line for line in grants.splitlines() if scope in line]
            if len(scoped) != 2:
                raise ValueError('Check MySQL database grant templates')
            routine = f"`{names['app_policy']}`.install_business_grants"
            install.extend(['DELIMITER //', f'CREATE PROCEDURE {routine}() SQL SECURITY INVOKER',
                            'BEGIN', '  IF @@GLOBAL.partial_revokes THEN'])
            install.extend('    ' + line.replace(scope, f' ON `{schema}`.* ') for line in scoped)
            install.append('  ELSE')
            escaped = schema.replace('_', r'\_')
            install.extend('    ' + line.replace(scope, f' ON `{escaped}`.* ') for line in scoped)
            install.extend(['  END IF;', 'END//', 'DELIMITER ;', f'CALL {routine}();', f'DROP PROCEDURE {routine};'])
            grants = '\n'.join(line for line in grants.splitlines() if scope not in line)
        install.append(grants)
    placeholders = {'tables': 'table_data', 'users': 'hr_data', 'logs': 'log_data'}
    for src in inputs:
        # This upgrade only retires obsolete objects. Never touch unrelated roles on a fresh server.
        if pg and src.name == 'V7__retire_obsolete_objects.sql':
            continue
        text = render(src.read_text(encoding='utf8'))
        for marker, key in placeholders.items():
            text = text.replace('${' + marker + '}', names[key])
        if '${' in text:
            raise ValueError('Unresolved migration placeholder in ' + src.name)
        install.extend(['', '-- ' + src.name, text.rstrip()])
    if pg:
        install.extend(['DROP SCHEMA app_meta RESTRICT;', 'RESET ROLE;', 'COMMIT;'])
    checks = ['-- Confirm the installation before starting the WAS.']
    if pg:
        checks.append('\\set ON_ERROR_STOP on')
    for schema, tables in [
            ('hr_data', ['users', 'user_attributes', 'user_attribute_columns', 'eai_settings', 'im_settings']),
            ('table_data' if pg else 'app_policy',
             ['table_registry', 'table_permissions', 'row_permissions', 'row_edit_grants', 'attribute_mappings',
              'import_requests'] + ([] if pg else ['policy_lock'])),
            ('log_data', ['audit_log', 'update_undo', 'bulk_update_previews'])]:
        for table in tables:
            name = render(schema + '.' + table)
            checks.append(f"SELECT '{names[table]}' AS object_name, count(*) AS row_count FROM {name};")
    return {'01-accounts.sql': '\n'.join(roles) + '\n', '02-install.sql': '\n'.join(install) + '\n',
            '03-check.sql': '\n'.join(checks) + '\n'}


def configure(engine, path, output, target):
    native = target == 'native'
    defaults = properties(ROOT / 'db-names.properties.example')
    supplied = native_names(engine, path) if native else properties(path)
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
        if names['app_migration'] in logins:
            raise ValueError('Keep the installation owner separate from WAS logins')
    elif len(set(names.values())) != len(names):
        raise ValueError('Database names must be distinct')
    for key, value in names.items():
        if native and key == 'flyway_schema_history' and not re.fullmatch('[a-z][a-z0-9_]{0,62}', value):
            raise ValueError('Invalid history table name')
        if native and key in ROLES and not re.fullmatch(r'[a-zA-Z][a-zA-Z0-9_.-]{0,62}', value):
            raise ValueError('Invalid DB account for ' + key)
        if native and value == 'app_meta':
            continue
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

    recipients = re.compile(r'\b(TO|FROM) (app_[a-z_]+(?:,\s*app_[a-z_]+)+);')

    def distinct_recipients(match):
        roles = {}
        for key in match[2].split(','):
            key = key.strip()
            roles.setdefault(names[key], key)
        return match[1] + ' ' + ', '.join(roles.values()) + ';'

    def render(text):
        if shared:
            text = recipients.sub(distinct_recipients, text)
        return token.sub(lambda m: identifiers.get(m[0], m[0]), text)

    dialect = 'postgresql' if engine == 'postgres' else 'mysql'
    migrations = ROOT / 'src/main/resources/db/migration' / dialect
    if not migrations.is_dir():
        migrations = ROOT / 'db/migration' / dialect
    inputs = sorted(migrations.glob('V*__*.sql'), key=lambda src: int(src.name[1:].split('__', 1)[0]))
    if not inputs:
        raise ValueError('Migration templates missing')
    files = {}
    if target == 'application':
        for src in inputs:
            files[f'templates/{src.name}'] = render(src.read_text())
        settings = {f'appl.db.names[{k}]': v for k, v in names.items() if k not in ROLES}
        settings['appl.db.use-login-roles'] = 'true'
        settings['appl.db.engine'] = engine
        settings['appl.db.migrations'] = 'filesystem:/run/appl-private/migration'
        files['application.properties'] = ''.join(f'{key}={value}\n' for key, value in settings.items())
    else:
        init = ROOT / ('db/init/01-roles.sql' if engine == 'postgres' else 'db/mysql/01-bootstrap.sh')
        bootstrap = render(init.read_text())
        if native:
            files = native_sql(engine, names, inputs, render, bootstrap)
        else:
            files[f'init/{init.name}'] = bootstrap
        if not native and engine == 'postgres':
            files['dba/rebind.sql'] = render((ROOT / 'db/upgrade/rebind.sql').read_text())
        elif not native:
            catalogs = [names[key] for key in ('app_policy', 'table_data', 'hr_data', 'log_data')]
            create = ''.join(f'CREATE DATABASE `{name}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;\n'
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
    parser.add_argument('engine', choices=['postgres', 'mysql'])
    parser.add_argument('--target', choices=['database', 'application', 'native'], required=True)
    parser.add_argument('--names', type=Path)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    try:
        output = args.output or ROOT / ('db-site' if args.target == 'application' else 'db-dba')
        path = args.names or ROOT / ('db.properties' if args.target == 'native' else 'db-names.properties')
        configure(args.engine, path, output, args.target)
        if args.target == 'native':
            print(f'{output}에 계정 생성, 설치 및 확인 SQL을 생성했습니다.')
    except (ValueError, OSError) as error:
        parser.exit(1, f'{error}\n')
