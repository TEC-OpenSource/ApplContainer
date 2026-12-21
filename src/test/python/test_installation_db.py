import runpy
import sys
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "scripts"))
install = runpy.run_path(str(ROOT / 'scripts/configure-db.py'))
jdbc_url = runpy.run_path(str(ROOT / 'scripts/credentials.py'))['jdbc_url']


class InstallationDatabaseTest(unittest.TestCase):
    def test_default_installation_preserves_migration_files(self):
        for engine, dialect in [('postgres', 'postgresql'), ('mysql', 'mysql')]:
            with self.subTest(engine=engine), tempfile.TemporaryDirectory() as tmp:
                output = Path(tmp) / 'db-site'
                output.mkdir()
                for _ in range(2):
                    install['configure'](engine, ROOT / 'db.properties.example', output, 'application')
                for source in (ROOT / 'src/main/resources/db/migration' / dialect).glob('V*.sql'):
                    text = (output / 'templates' / source.name).read_text()
                    for key, value in install['LOGINS'].items():
                        text = text.replace('@' + key + '@', value)
                    self.assertEqual(source.read_bytes(), text.encode())

    def test_custom_names_apply_to_flyway_role_table_and_rebind(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            config = base / 'names'
            config.write_text('ddl_user=company_ddl\nusers=employees\ntable_registry=company_registry\n')
            output = base / 'site'
            install['configure']('postgres', config, output, 'application')
            migration = (output / 'templates/V3__users_and_policies.sql').read_text()
            self.assertIn('ALTER TABLE init_system_data."employees" SET SCHEMA "${users}"', migration)
            self.assertFalse(any('company_ddl' in f.read_text() for f in output.rglob('*') if f.is_file()))
            install['configure']('postgres', config, base / 'database', 'dba')
            rebind = (base / 'database/dba/rebind.sql').read_text()
            self.assertIn(':"policy_schema"."company_registry"', rebind)
            self.assertIn("'company_ddl'::regrole", rebind)
            config.write_text('users=other_users\n')
            with self.assertRaises(ValueError):
                install['configure']('postgres', config, output, 'application')

    def test_invalid_configuration_leaves_no_files(self):
        for entry in ('crud_user=ddl_user', 'unknown=name', 'query_user=pg_admin', 'users=bad.name'):
            with self.subTest(entry=entry), tempfile.TemporaryDirectory() as tmp:
                config = Path(tmp) / 'names'
                config.write_text(entry)
                with self.assertRaises(ValueError):
                    install['configure']('postgres', config, Path(tmp) / 'site', 'application')
                self.assertFalse((Path(tmp) / 'site').exists())

    def test_default_endpoint_requires_server_identity(self):
        self.assertIn('sslmode=verify-full', jdbc_url('postgres', 'db.internal', '5432', 'work'))
        self.assertIn('sslMode=VERIFY_IDENTITY', jdbc_url('mysql', '::1', '3306', ''))
        for args in [('mysql', 'db?sslMode=DISABLED', '3306', ''),
                     ('postgres', 'db', '0', 'work'), ('postgres', 'db', '5432', '')]:
            with self.assertRaises(ValueError):
                jdbc_url(*args)


class WasCredentialTest(unittest.TestCase):
    def test_all_was_files_exclude_site_logins(self):
        for engine in ('postgres', 'mysql'):
            with self.subTest(engine=engine), tempfile.TemporaryDirectory() as tmp:
                base = Path(tmp)
                names = {role: 'corp_login_' + str(i) for i, role in enumerate(install['ROLES'])}
                config = base / 'db.properties'
                config.write_text(''.join(f'{role}={name}\n' for role, name in names.items()))
                output = base / 'db-site'
                install['configure'](engine, config, output, 'application')
                for file in output.rglob('*'):
                    if file.is_file():
                        self.assertFalse(any(name in file.read_text() for name in names.values()))
                self.assertFalse((output / 'init').exists())
                self.assertFalse((output / 'dba').exists())

    def test_full_init_requires_a_confirmed_empty_project(self):
        import credentials
        from unittest.mock import patch
        for engine in ('mysql', 'postgres'):
            for status in (0, 125):
                with self.subTest(engine=engine, status=status), patch('subprocess.run') as run, \
                        patch.object(credentials, 'prepare_key') as prepare:
                    run.return_value.returncode = status
                    with self.assertRaises(ValueError):
                        credentials.initialize('image', ['application', engine], False, 'test', engine)
                    prepare.assert_not_called()

    def test_legacy_password_vault_converts_in_one_run_and_remains_valid(self):
        from unittest.mock import patch
        import credentials
        for engine in ('postgres', 'mysql'):
            for action in ('upgrade', 'was_accounts'):
                with self.subTest(engine=engine, action=action), tempfile.TemporaryDirectory() as tmp:
                    base = Path(tmp)
                    (base / 'ready').touch()
                    names = {key: 'corp_' + key.lower() for key in credentials.LOGINS}
                    (base / 'env.properties').write_text(''.join(f'{key}={value}\n' for key, value in names.items()))
                    passwords = {key: 'existing-' + key for key in credentials.APPLICATION}
                    expected = {**passwords, **names}
                    with patch.object(credentials, 'VAULT', base), patch.object(credentials, 'ROOT', base), \
                            patch.object(credentials, 'read_vault', side_effect=[passwords.copy(), expected.copy()]), \
                            patch.object(credentials, 'seal') as seal:
                        converted = credentials.verify('image', ['application'], engine, **{action: True})
                        self.assertEqual(converted, expected)
                        self.assertEqual(credentials.verify('image', ['application'], engine), expected)
                        seal.assert_called_once_with('image', 'application', base / 'application/secrets.cms', expected)

    def test_legacy_password_mismatch_preserves_vault_and_env(self):
        import base64
        from unittest.mock import patch
        import credentials
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            (base / 'ready').touch()
            (base / 'application').mkdir()
            vault = base / 'application/secrets.cms'
            vault.write_bytes(b'original')
            config = base / 'env.properties'
            config.write_text('CRUD_PASSWORD=different\n')
            old = b''.join(k.encode() + b'=' + base64.b64encode(b'original-password') + b'\n'
                           for k in credentials.APPLICATION)
            with patch.object(credentials, 'VAULT', base), patch.object(credentials, 'ROOT', base), \
                    patch.object(credentials, 'decrypt', return_value=old), patch.object(credentials, 'seal') as seal:
                with self.assertRaisesRegex(ValueError, 'passwords differ'):
                    credentials.verify('image', ['application'], 'postgres', upgrade=True)
                seal.assert_not_called()
            self.assertEqual(vault.read_bytes(), b'original')
            self.assertEqual(config.read_text(), 'CRUD_PASSWORD=different\n')

    def test_existing_was_requires_login_names_before_converting_unattended(self):
        import base64
        from unittest.mock import patch
        import credentials
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            (base / 'ready').write_text('application\npostgres\n')
            (base / 'application').mkdir()
            file = base / 'application/secrets.cms'
            file.write_bytes(b'original')
            (base / 'env.properties').write_text('')
            raw = b''.join(k.encode() + b'=' + base64.b64encode(b'existing') + b'\n'
                           for k in credentials.APPLICATION)
            with patch.object(credentials, 'VAULT', base), patch.object(credentials, 'ROOT', base), \
                    patch.object(credentials, 'decrypt', return_value=raw), patch.object(credentials, 'seal') as seal, \
                    patch.object(sys.stdin, 'isatty', return_value=False):
                with self.assertRaisesRegex(ValueError, 'terminal'):
                    credentials.verify('image', ['application'], 'mysql', was_accounts=True)
                seal.assert_not_called()
            self.assertEqual(file.read_bytes(), b'original')

    def test_existing_login_is_a_jdbc_value(self):
        import credentials
        values = dict(credentials.LOGINS, APP_USER='Service.App', DDL_USER='DB-Writer')
        for engine in ('postgres', 'mysql'):
            credentials.check_names(values, engine)
            with self.assertRaises(ValueError):
                credentials.check_names(dict(values, APP_USER='bad\nname'), engine)


class WasAccountUpdateTest(unittest.TestCase):
    def setUp(self):
        import credentials
        self.current = {**credentials.LOGINS, **dict.fromkeys(credentials.APPLICATION, 'current-password')}

    def update(self, inputs, current=None, actions=('저장',), test_only=False, failure=None, account='query'):
        import credentials
        from unittest.mock import patch
        with patch.object(sys.stdin, 'isatty', return_value=True), \
                patch.object(credentials.getpass, 'getpass', side_effect=inputs), \
                patch('builtins.input', side_effect=actions), patch('builtins.print'), \
                patch.object(credentials, 'test_was_login', side_effect=failure) as probe, \
                patch.object(credentials, 'seal') as seal:
            self.probe, self.seal = probe, seal
            credentials.update_was_account('image', 'postgres', account, current or self.current, 'installation', test_only)
            return seal.call_args.args[-1] if seal.called else None

    def test_probe_only_never_prompts_to_save(self):
        self.assertIsNone(self.update(['', 'candidate', 'candidate'], actions=(), test_only=True))
        self.probe.assert_called_once_with('image', 'postgres', 'installation', 'query_user', 'candidate', b'')

    def test_probe_failure_or_declined_save_preserves_vault(self):
        with self.assertRaisesRegex(ValueError, 'connection failed'):
            self.update(['reader_new', ''], actions=('',), failure=ValueError('connection failed'))
        self.seal.assert_not_called()
        for confirmation in ('', 'other'):
            self.assertIsNone(self.update(['reader_new', ''], actions=('', confirmation)))
            self.probe.assert_called_once()
        self.assertIsNone(self.update(['reader_new', ''], actions=('q',)))
        self.probe.assert_not_called()

    def test_save_exact_tested_candidate(self):
        result = self.update(['reader_new', 'candidate', 'candidate'], actions=('', '저장'))
        self.probe.assert_called_once_with('image', 'postgres', 'installation', 'reader_new', 'candidate', b'')
        self.assertEqual(result, dict(self.current, QUERY_ROLE='query_user', QUERY_USER='reader_new', QUERY_PASSWORD='candidate'))

    def test_app_login_preserves_grant_target(self):
        result = self.update(['service_new', 'candidate', 'candidate'], actions=('', '저장'), account='app')
        self.probe.assert_called_once_with('image', 'postgres', 'installation', 'service_new', 'candidate', b'')
        self.assertEqual(result, dict(self.current, APP_ROLE='app_user', APP_USER='service_new', APP_PASSWORD='candidate'))

    def test_password_only(self):
        self.assertEqual(self.update(['', 'new', 'new']), dict(self.current, QUERY_PASSWORD='new'))

    def test_shared_password_update_keeps_all_pools_consistent(self):
        import credentials
        current = {credentials.NATIVE_SETTINGS: 'native', **dict.fromkeys(credentials.RUNTIME_USERS, 'one_login'),
                   **dict.fromkeys(credentials.RUNTIME_FIELDS - set(credentials.RUNTIME_USERS), 'previous')}
        self.assertIsNone(self.update(['', 'next', 'next'], current, actions=(), test_only=True))
        updated = self.update(['', 'next', 'next'], current)
        for key in credentials.RUNTIME_USERS:
            self.assertEqual(updated[key.replace('_USER', '_PASSWORD')], 'next')
            self.assertEqual(current[key.replace('_USER', '_PASSWORD')], 'previous')

    def test_login_changes_preserve_original_database_role(self):
        first = self.update(['reader_next', ''])
        self.assertEqual(first, dict(self.current, QUERY_USER='reader_next', QUERY_ROLE='query_user'))
        second = self.update(['reader_final', 'secret', 'secret'], first)
        self.assertEqual(second, dict(first, QUERY_USER='reader_final', QUERY_PASSWORD='secret'))

    def test_skipped_fields_and_failed_input_do_not_save(self):
        self.assertIsNone(self.update(['', '']))
        self.assertIsNone(self.update(['query_user', 'current-password']))
        for inputs in (['crud_user'], ['', 'new', 'different']):
            with self.assertRaises(ValueError):
                self.update(inputs)
        with self.assertRaises(KeyboardInterrupt):
            self.update(['reader_new', KeyboardInterrupt()])
        self.assertEqual(self.current['QUERY_USER'], 'query_user')

    def test_probe_rejects_another_installation_before_sending_credentials(self):
        import credentials
        from unittest.mock import patch
        with patch.object(credentials, 'running_container', return_value='container'), \
                patch.object(credentials, 'run', return_value=b'/different/installation'), \
                patch.object(credentials.subprocess, 'run') as execute:
            with self.assertRaisesRegex(ValueError, 'different credential directory'):
                credentials.test_was_login('image', 'mysql', 'other-project', 'candidate', 'password')
            execute.assert_not_called()

    def test_probe_credentials_travel_only_on_stdin(self):
        import base64
        import credentials
        from types import SimpleNamespace
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as tmp:
            vault = Path(tmp)
            with patch.object(credentials, 'VAULT', vault), \
                    patch.object(credentials, 'running_container', return_value='container'), \
                    patch.object(credentials, 'run', return_value=str(vault/'application').encode()), \
                    patch.object(credentials.subprocess, 'run', return_value=SimpleNamespace(returncode=0)) as execute:
                credentials.test_was_login('image', 'postgres', 'project', 'test_login', 'test_secret')
            args, kwargs = execute.call_args
            for value in ('test_login', 'test_secret'):
                self.assertNotIn(value, str(args))
            fields = kwargs['input'].splitlines()
            self.assertEqual([base64.b64decode(field) for field in fields], [b'', b'test_login', b'test_secret'])


class ExistingDatabaseTest(unittest.TestCase):
    def test_existing_mysql_logins_are_independent_of_role_and_ddl_policy(self):
        import credentials
        text = (ROOT / 'example/mysql-dba/db.properties.example').read_text()
        text = text.replace('APP_PASSWORD=\n', 'APP_PASSWORD=one\n').replace('CRUD_PASSWORD=\n', 'CRUD_PASSWORD=two\n')
        values, clean = credentials.native_values(text, 'mysql', {})
        self.assertNotIn('objects-by-dba', values[credentials.NATIVE_SETTINGS])
        self.assertNotIn('orchard_app', clean)
        self.assertNotIn('orchard_owner', clean)
        self.assertEqual(credentials.native_values(clean, 'mysql', values), (values, clean))
        was_config = clean.replace('# DB_USE_TRIGGERS=false', 'DB_USE_TRIGGERS=false')
        switched, sanitized = credentials.native_values(was_config, 'mysql', values)
        self.assertEqual(sanitized, was_config)
        self.assertIn('appl.db.use-triggers=false\n', switched[credentials.NATIVE_SETTINGS])
        for key in values.keys() - {credentials.NATIVE_SETTINGS}:
            self.assertEqual(switched[key], values[key])
        for field in ('APP', 'QUERY'):
            self.assertEqual((values[field + '_USER'], values[field + '_PASSWORD']), ('orchard_app', 'one'))
        for field in ('CRUD', 'DDL'):
            self.assertEqual((values[field + '_USER'], values[field + '_PASSWORD']), ('orchard_owner', 'two'))
        restricted = clean.replace('DB_OBJECTS_BY_DBA=false', 'DB_OBJECTS_BY_DBA=true')
        locked, _ = credentials.native_values(restricted, 'mysql', values)
        self.assertIn('appl.db.objects-by-dba=true\n', locked[credentials.NATIVE_SETTINGS])
        self.assertEqual(locked['DDL_USER'], 'orchard_owner')
        self.assertEqual(locked['QUERY_USER'], 'orchard_app')
        other = text.replace('QUERY_USER=orchard_app', 'QUERY_USER=orchard_owner')
        changed, _ = credentials.native_values(other, 'mysql', locked)
        self.assertEqual(changed['QUERY_PASSWORD'], 'two')
        self.assertEqual(changed['APP_PASSWORD'], 'one')
        self.assertNotIn('objects-by-dba', changed[credentials.NATIVE_SETTINGS])

    def test_dba_mode_keeps_only_the_service_login_and_rotates_all_pools(self):
        import credentials
        text = ('DB_OBJECTS_BY_DBA=true\nDB_HOST=mysql.orchard.invalid\nDB_NAME=orchard_lab\n'
                'DB_SCHEMA=orchard_lab\nAPP_USER=orchard_app\nAPP_PASSWORD=\n')
        text = text.replace('APP_PASSWORD=\n', 'APP_PASSWORD=test=<A>\n')
        old = {'DDL_USER': 'old-owner', 'MIGRATION_PASSWORD': 'old-pass'}
        values, clean = credentials.native_values(text, 'mysql', old)
        self.assertIn('appl.db.objects-by-dba=true\n', values[credentials.NATIVE_SETTINGS])
        self.assertNotIn('MIGRATION_PASSWORD', values)
        self.assertNotIn('old-owner', values.values())
        self.assertEqual(values['APP_USER'], 'orchard_app')
        self.assertNotIn('orchard_app', clean)
        self.assertNotIn('mysql.orchard.invalid', clean)
        self.assertNotIn('test=<A>', clean)
        self.assertEqual(credentials.native_values(clean, 'mysql', values), (values, clean))
        enabled = clean.replace('DB_OBJECTS_BY_DBA=true', 'DB_OBJECTS_BY_DBA=false')
        with self.assertRaises(ValueError):
            credentials.native_values(enabled, 'mysql', values)
        enabled += ('CRUD_USER=other\nCRUD_PASSWORD=newpass\nQUERY_USER=@vault\nQUERY_PASSWORD=\n'
                    'DDL_USER=other\nDDL_PASSWORD=\n')
        switched, masked = credentials.native_values(enabled, 'mysql', values)
        self.assertEqual(switched['APP_USER'], switched['QUERY_USER'])
        self.assertEqual(switched['APP_PASSWORD'], switched['QUERY_PASSWORD'])
        self.assertEqual(switched['DDL_USER'], 'other')
        self.assertEqual(switched['DDL_PASSWORD'], 'newpass')
        self.assertNotIn('objects-by-dba', switched[credentials.NATIVE_SETTINGS])
        self.assertEqual(credentials.native_values(masked, 'mysql', switched), (switched, masked))
        edited = clean.replace('APP_USER=@vault', 'APP_USER=svc.beta').replace('APP_PASSWORD=@vault', 'APP_PASSWORD=test2')
        changed, saved = credentials.native_values(edited, 'mysql', values)
        self.assertEqual(saved, clean)
        for key in credentials.RUNTIME_USERS:
            self.assertEqual(changed[key], 'svc.beta')
            self.assertEqual(changed[key.replace('_USER', '_PASSWORD')], 'test2')
        for engine, wrong in [('postgres', text), ('mysql', text + 'DDL_USER=another\n'),
                              ('mysql', text.replace('DB_SCHEMA=orchard_lab', 'DB_SCHEMA=')),
                              ('mysql', text.replace('DB_NAME=orchard_lab', 'DB_NAME=Different'))]:
            with self.assertRaises(ValueError):
                credentials.native_values(wrong, engine, {})

    def setUp(self):
        import credentials
        self.config = ''.join(f'{key}={value}\n{key.replace("_USER", "_PASSWORD")}=p #$:=${{text}}\n'
                              for key, value in credentials.LOGINS.items() if key in credentials.RUNTIME_USERS)

    def test_was_template_and_db_defaults(self):
        import credentials
        for file in ('env.properties.example', 'env.mysql.properties.example', 'deploy/application/env.properties.example'):
            settings = (ROOT / file).read_text()
            self.assertNotRegex(settings, r'(?m)^(DB_|MYSQL_|POSTGRES_|(?:APP|QUERY|DDL|CRUD|MIGRATION)_(?:USER|PASSWORD))')
        template = (ROOT / 'db.properties.example').read_text()
        mappings = install['default_names']()
        for key in mappings.keys() - install['ROLES'] - {'flyway_schema_history'}:
            self.assertIn(f'\n{key}={key}\n', template)
        for engine, port, tls in [('mysql', '3306', 'VERIFY_IDENTITY'), ('postgres', '5432', 'verify-full')]:
            source = template.replace('DB_HOST=\n', 'DB_HOST=db.internal\n')
            if engine == 'postgres':
                source = source.replace('DB_NAME=\n', 'DB_NAME=work\n')
            for key in credentials.RUNTIME_FIELDS:
                source = source.replace(key + '=\n', key + '=test\n')
            values, cleaned = credentials.native_values(source, engine, {})
            self.assertIn('db.internal:' + port + '/', values[credentials.ENDPOINT])
            self.assertIn(tls, values[credentials.ENDPOINT])
            self.assertIn('DB_SSL_ENABLED=true', cleaned)
            self.assertIn('DB_POOL_SIZE=8\n', values[credentials.NATIVE_SETTINGS])
            self.assertIn('DB_CONNECTION_TIMEOUT_MS=10000\n', values[credentials.NATIVE_SETTINGS])
            self.assertEqual(credentials.native_values(cleaned, engine, values), (values, cleaned))

    def test_explicit_plaintext_and_switch_back_using_vault(self):
        import credentials
        for engine, off, on in [('mysql', 'sslMode=DISABLED', 'VERIFY_IDENTITY'),
                                ('postgres', 'sslmode=disable', 'verify-full')]:
            source = self.config + 'DB_HOST=192.0.2.3\nDB_NAME=work\nDB_SSL_ENABLED=false\n'
            values, cleaned = credentials.native_values(source, engine, {})
            url = values[credentials.ENDPOINT]
            self.assertIn(off, url)
            self.assertNotIn('appl-tls', url)
            self.assertNotIn('192.0.2.3', cleaned)
            self.assertIn('DB_SSL_ENABLED=false', cleaned)
            self.assertEqual(credentials.native_values(cleaned, engine, values), (values, cleaned))
            for setting in ('DB_SSL_ENABLED=true\n', ''):
                secure, _ = credentials.native_values(cleaned.replace('DB_SSL_ENABLED=false\n', setting), engine, values)
                self.assertIn(on, secure[credentials.ENDPOINT])
                self.assertNotIn('allowPublicKeyRetrieval', secure[credentials.ENDPOINT])

    def test_reject_malformed_options_and_colon_mapping(self):
        import credentials
        for option in ('hr_data : test', 'users:test_users', 'DB_SSL_ENABLED=',
                       'DB_SSL_ENABLED=false\nDB_SSL_ENABLED=true', 'DB_SSL_ENABLED=no',
                       'DB_SSL_ENABLED=false&other', 'DB_CONNECTION_TIMEOUT_MS=249', 'DB_POOL_SIZE=0',
                       'DB_POOL_SIZE=-5', 'DB_POOL_SIZE=abc', 'DB_POOL_SIZE=2147483648'):
            source = self.config + 'DB_HOST=server\nDB_NAME=work\n' + option
            with self.subTest(option=option), self.assertRaises(ValueError):
                credentials.native_values(source, 'postgres', {})
            with tempfile.TemporaryDirectory() as tmp, self.assertRaises(ValueError):
                path = Path(tmp) / 'config'
                path.write_text(source)
                install['configure']('mysql', path, Path(tmp) / 'sql', 'native')

    def test_encrypt_once_and_edit_one_field(self):
        import credentials
        for engine in ('postgres', 'mysql'):
            with self.subTest(engine=engine):
                source = self.config + 'users=corp_users\nDB_HOST=corp.example\nDB_NAME=corp\n'
                values, cleaned = credentials.native_values(source, engine, {})
                self.assertEqual(10, cleaned.count('=@vault'))
                self.assertIn('users=corp_users', cleaned)
                self.assertNotIn('corp.example', cleaned)
                self.assertNotIn('query_user', cleaned)
                self.assertNotIn('MIGRATION_PASSWORD', values)
                self.assertEqual(values['APP_PASSWORD'], 'p #$:=${text}')
                self.assertIn('appl.db.names[users]=corp_users', values[credentials.NATIVE_SETTINGS])
                self.assertIn('spring.flyway.enabled=false', values[credentials.NATIVE_SETTINGS])
                self.assertEqual(credentials.native_values(cleaned, engine, values), (values, cleaned))
                changed = cleaned.replace('APP_PASSWORD=@vault', 'APP_PASSWORD=changed')
                self.assertEqual(credentials.native_values(changed, engine, values),
                                 (dict(values, APP_PASSWORD='changed'), cleaned))

    def test_reapply_each_application_setting_after_initial_save(self):
        import credentials
        template = (ROOT / 'db.properties.example').read_text()
        source = template.replace('DB_HOST=\n', 'DB_HOST=db.internal\n').replace('DB_NAME=\n', 'DB_NAME=work\n')
        source = source.replace('_PASSWORD=\n', '_PASSWORD=initial\n')
        source += 'CRUD_ROLE=writer\nQUERY_ROLE=reader\n'
        for engine in ('postgres', 'mysql'):
            previous, saved = credentials.native_values(source, engine, {})
            for line in saved.splitlines():
                if not line or line.startswith('#'):
                    continue
                key = line.split('=', 1)[0]
                replacement = {'DB_HOST': 'new-db.internal', 'DB_PORT': '15432', 'DB_SSL_ENABLED': 'false',
                               'DB_POOL_SIZE': '5', 'DB_CONNECTION_TIMEOUT_MS': '5300'}.get(key, 'new_' + key.lower())
                with self.subTest(engine=engine, key=key):
                    edited = saved.replace('\n' + line + '\n', f'\n{key}={replacement}\n')
                    values, cleaned = credentials.native_values(edited, engine, previous)
                    if key in credentials.RUNTIME_FIELDS | {'CRUD_ROLE', 'QUERY_ROLE'}:
                        self.assertEqual(values, {**previous, key: replacement})
                    elif key in credentials.ENDPOINT_FIELDS or key == 'DB_SSL_ENABLED':
                        endpoint = values[credentials.ENDPOINT]
                        self.assertNotEqual(endpoint, previous[credentials.ENDPOINT])
                        self.assertIn('disable' if key == 'DB_SSL_ENABLED' else replacement, endpoint.lower())
                    else:
                        settings = values[credentials.NATIVE_SETTINGS].splitlines()
                        if key in credentials.POOL_FIELDS:
                            self.assertIn(f'{key}={replacement}', settings)
                        else:
                            for name in credentials.SCHEMAS if key == 'DB_SCHEMA' else (key,):
                                self.assertIn(f'appl.db.names[{name}]={replacement}', settings)
                    self.assertEqual(cleaned, saved if line.endswith('=@vault') else edited)
                    self.assertEqual(credentials.native_values(cleaned, engine, values), (values, cleaned))

    def test_shared_logins_use_one_password_and_can_rotate_from_one_field(self):
        import credentials
        config = ('APP_USER=test_app\nCRUD_USER=test_app\nQUERY_USER=test_app\nDDL_USER=test_app\n'
                  'APP_PASSWORD=first\nCRUD_PASSWORD=\nQUERY_PASSWORD=\nDDL_PASSWORD=\n')
        for engine in ('postgres', 'mysql'):
            with self.subTest(engine=engine):
                values, cleaned = credentials.native_values(config, engine, {})
                self.assertEqual(cleaned.count('=@vault'), 8)
                self.assertEqual(credentials.native_values(cleaned, engine, values), (values, cleaned))
                changed = cleaned.replace('DDL_PASSWORD=@vault', 'DDL_PASSWORD=second')
                updated, masked = credentials.native_values(changed, engine, values)
                self.assertEqual(cleaned, masked)
                for key in credentials.RUNTIME_USERS:
                    self.assertEqual(updated[key.replace('_USER', '_PASSWORD')], 'second')
                with self.assertRaisesRegex(ValueError, 'Conflicting DB passwords'):
                    credentials.native_values(config.replace('DDL_PASSWORD=', 'DDL_PASSWORD=other'), engine, {})
                with self.assertRaisesRegex(ValueError, 'Missing DB password'):
                    credentials.native_values(config.replace('=first', '='), engine, {})
                with self.assertRaises(ValueError):
                    credentials.check_names(dict(credentials.LOGINS, CRUD_USER='query_user'), engine)

    def test_shared_schema_applies_to_the_was_and_saved_settings(self):
        import credentials
        for engine in ('postgres', 'mysql'):
            with self.subTest(engine=engine):
                active = credentials.SCHEMAS
                names = 'users=TABLE\ntable_registry=App_Registry\n'
                defaults = ''.join(f'{key}={key}\n' for key in active)
                source = self.config + 'DB_SCHEMA=TEST\n' + defaults + names
                initial, stored = credentials.native_values(source, engine, {})
                reloaded, _ = credentials.native_values(stored, engine, initial)
                explicit, _ = credentials.native_values(
                    self.config + ''.join(f'{key}=TEST\n' for key in active) + names, engine, {})
                settings = initial[credentials.NATIVE_SETTINGS]
                self.assertEqual(settings, reloaded[credentials.NATIVE_SETTINGS])
                self.assertEqual(settings, explicit[credentials.NATIVE_SETTINGS])
                for key in active:
                    self.assertIn(f'appl.db.names[{key}]=TEST\n', settings)
                self.assertIn('appl.db.names[users]=TABLE\n', settings)
                self.assertIn('appl.db.names[table_registry]=App_Registry\n', settings)

    def test_invalid_schema_and_table_combinations(self):
        import credentials
        for engine in ('postgres', 'mysql'):
            for names in ('DB_SCHEMA=TEST\nhr_data=Other', 'DB_SCHEMA=PG_Test', 'DB_SCHEMA=PUBLIC',
                          'DB_SCHEMA=init_system_data', 'policy_data=init_table_data',
                          'DB_SCHEMA=Bad.Name', 'table_data=X\nhr_data=x', 'hr_data=X\nlog_data=X',
                          'users=Audit_Log', 'users=APPL_WORK_temp', 'users=FLYWAY_SCHEMA_HISTORY'):
                with self.subTest(engine=engine, names=names), self.assertRaises(ValueError):
                    credentials.native_values(self.config + names, engine, {})

    def test_invalid_or_ambiguous_names(self):
        import credentials
        for extra in ('users=table_registry', 'users=bad.name', 'hr_data=public', 'users=foo; DROP',
                      'APP_USER=repeated', 'APP_ROLE=invalid', 'unknown=employees', 'users:a\nusers:b',
                      'DB_HOST=@vault', 'users=pg_catalog', 'DB_HOST=host?options'):
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                credentials.native_values(self.config + extra, 'postgres', {})

    def test_failure_does_not_replace_file_or_previous_vault(self):
        import credentials
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            config = base / 'db.properties'
            config.write_text(self.config + 'DB_HOST=db.internal\n')
            (base / 'db.properties.example').write_bytes((ROOT / 'db.properties.example').read_bytes())
            directory = base / 'application'
            directory.mkdir()
            vault = directory / 'secrets.cms'
            vault.write_bytes(b'previous')
            with patch.object(credentials, 'ROOT', base), patch.object(credentials, 'VAULT', base), \
                    patch.object(credentials, 'read_vault', return_value={}), patch.object(credentials, 'prepare_key'), \
                    patch.object(credentials, 'encrypt', side_effect=ValueError('seal failed')):
                with self.assertRaisesRegex(ValueError, 'seal failed'):
                    credentials.apply_file('image', 'mysql')
            self.assertEqual(config.read_text(), self.config + 'DB_HOST=db.internal\n')
            self.assertEqual(vault.read_bytes(), b'previous')

    def test_file_probe_keeps_supplied_and_saved_values_separate(self):
        import credentials
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            config = base / 'db.properties'
            config.write_text(self.config + 'DB_HOST=db.internal\nDB_NAME=corp\n')
            original = config.read_bytes()
            (base / 'db.properties.example').write_bytes((ROOT / 'db.properties.example').read_bytes())
            with patch.object(credentials, 'ROOT', base), patch.object(credentials, 'VAULT', base), \
                    patch.object(credentials, 'test_was_login') as probe, patch('builtins.print'), \
                    patch.object(credentials, 'prepare_key') as prepare:
                credentials.apply_file('image', 'postgres', 'running-project')
                self.assertEqual(probe.call_count, 4)
                self.assertIn(b'jdbc:postgresql://db.internal:5432/corp?', probe.call_args.args[-1])
                probe.side_effect = ValueError('login failed')
                with self.assertRaisesRegex(ValueError, 'login failed'):
                    credentials.apply_file('image', 'postgres', 'running-project')
                prepare.assert_not_called()
            self.assertEqual(config.read_bytes(), original)
            self.assertFalse((base / 'application/secrets.cms').exists())


class InitialAdminTest(unittest.TestCase):
    def probe(self, state, inputs=(), code=0, tty=True):
        import base64
        import credentials
        from types import SimpleNamespace
        from unittest.mock import patch
        values = {credentials.ENDPOINT: 'jdbc:postgresql://db/work', 'APP_USER': 'custom_login',
                  'APP_PASSWORD': 'test-password', credentials.NATIVE_SETTINGS: 'appl.db.names[users]=EMPLOYEES'}
        result = SimpleNamespace(returncode=code, stdout=state)
        with tempfile.TemporaryDirectory() as tmp, patch.object(credentials, 'ROOT', Path(tmp)), \
                patch.dict('os.environ', DB_TLS_DIR=tmp), patch.object(sys.stdin, 'isatty', return_value=tty), \
                patch.object(credentials.subprocess, 'run', return_value=result) as run, \
                patch.object(credentials.getpass, 'getpass', side_effect=inputs) as prompt, patch('builtins.print'):
            self.prompt = prompt
            password = credentials.initial_admin_password('image', 'postgres', values)
            args, kwargs = run.call_args
            self.assertIn('admin-state', args[0])
            for value in values.values():
                self.assertNotIn(value, str(args))
            self.assertEqual([base64.b64decode(v).decode() for v in kwargs['input'].splitlines()],
                             list(values.values()))
            return password

    def test_admin_probe_uses_compose_tls_directory(self):
        import credentials
        from unittest.mock import patch
        values = {credentials.ENDPOINT: 'jdbc:mysql://db/', 'APP_USER': 'login',
                  'APP_PASSWORD': 'test-password', credentials.NATIVE_SETTINGS: ''}
        with tempfile.TemporaryDirectory() as tmp, patch.object(credentials, 'ROOT', Path(tmp)), \
                patch.dict('os.environ', DB_TLS_DIR=''), patch.object(credentials.subprocess, 'run') as run:
            run.return_value.returncode = 0
            run.return_value.stdout = b'ready'
            for setting, directory in [('', 'db/tls'), ('DB_TLS_DIR=./db-tls', 'db-tls')]:
                (Path(tmp)/'env.properties').write_text(setting)
                tls = Path(tmp)/directory
                tls.mkdir(parents=True)
                credentials.initial_admin_password('image', 'mysql', values)
                self.assertIn(f'{tls}:/etc/appl-tls:ro,z', run.call_args.args[0])

    def test_only_empty_table_prompts_twice(self):
        self.assertIsNone(self.probe(b'ready\n', tty=False))
        self.prompt.assert_not_called()
        self.assertEqual(self.probe(b'empty\n', ['first', 'first']), 'first')
        self.assertEqual(self.prompt.call_count, 2)

    def test_missing_admin_or_failed_probe_never_bootstraps(self):
        for state, code in [(b'missing', 0), (b'', 0), (b'empty', 21), (b'empty', 22), (b'', 124)]:
            with self.subTest(state=state, code=code), self.assertRaises(ValueError):
                self.probe(state, code=code)
            self.prompt.assert_not_called()

    def test_requires_interactive_confirmed_bcrypt_password(self):
        with self.assertRaisesRegex(ValueError, '터미널'):
            self.probe(b'empty', tty=False)
        for inputs in ([''], ['한' * 25], ['first', 'different']):
            with self.assertRaises(ValueError):
                self.probe(b'empty', inputs)


class NativeInstallationTest(unittest.TestCase):
    def test_was_managed_schema_has_no_stored_programs(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'db.properties'
            output = Path(tmp) / 'setup'
            text = (ROOT / 'example/mysql-dba/db.properties.example').read_text().replace(
                '# DB_USE_TRIGGERS=false', 'DB_USE_TRIGGERS=false')
            path.write_text(text)
            install['configure']('mysql', path, output, 'native', existing_accounts=True)
            sql = '\n'.join(f.read_text() for f in output.glob('*.sql'))
            self.assertNotRegex(sql, r'(?i)\b(GRANT|REVOKE|FUNCTION|PROCEDURE|TRIGGER|DEFINER|EXECUTE|DELIMITER)\b')
            self.assertNotIn('appl_managed_id', sql)
            self.assertNotIn('log_bin', sql)
            self.assertEqual(sql.count('CREATE TABLE '), 15)
            self.assertIn('DB_USE_TRIGGERS=false', (output / 'README.txt').read_text())
            with self.assertRaisesRegex(ValueError, '--business-table'):
                install['configure']('mysql', path, output, 'native', business_table='items', existing_accounts=True)
            with self.assertRaisesRegex(ValueError, '--existing-accounts'):
                install['configure']('mysql', path, output, 'native')
            for engine, content in [
                    ('postgres', text), ('mysql', text.replace('DB_SCHEMA=orchard_lab', 'DB_SCHEMA=')),
                    ('mysql', text.replace('DB_OBJECTS_BY_DBA=false', 'DB_OBJECTS_BY_DBA=true')),
                    ('mysql', text.replace('DB_USE_TRIGGERS=false', 'DB_USE_TRIGGERS=no'))]:
                path.write_text(content)
                with self.assertRaisesRegex(ValueError, 'DB_USE_TRIGGERS'):
                    install['configure'](engine, path, output, 'native', existing_accounts=True)

    def test_existing_mysql_accounts_skip_grants_without_disabling_web_ddl(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'db.properties'
            output = Path(tmp) / 'setup'
            path.write_text((ROOT / 'example/mysql-dba/db.properties.example').read_text())
            install['configure']('mysql', path, output, 'native', existing_accounts=True)
            checks = (output / '05-check.sql').read_text()
            self.assertIn('SELECT @@GLOBAL.log_bin,', (output / 'README.txt').read_text())
            self.assertIn('@@GLOBAL.log_bin_trust_function_creators', checks)
            self.assertNotIn('SET GLOBAL', checks)
            self.assertEqual(sorted(f.name for f in output.iterdir()),
                             ['02-create.sql', '04-insert.sql', '05-check.sql', 'README.txt'])
            self.assertIn('Table Management', (output / 'README.txt').read_text())
            for file in output.glob('*.sql'):
                self.assertNotRegex(file.read_text(), r'(?i)\b(GRANT|REVOKE|CREATE (DATABASE|ROLE|USER)|SET ROLE)\b|orchard_app|orchard_owner')
            for engine, text in [('postgres', path.read_text()), ('mysql', path.read_text().replace('DB_SCHEMA=orchard_lab', 'DB_SCHEMA='))]:
                path.write_text(text)
                with self.assertRaisesRegex(ValueError, 'requires MySQL Application and DB_SCHEMA'):
                    install['configure'](engine, path, output, 'native', existing_accounts=True)

    def test_dba_scripts_use_existing_schema_and_no_account_or_grant_sql(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            config = base / 'settings'
            config.write_text('DB_OBJECTS_BY_DBA=true\nAPP_USER=@vault\nAPP_PASSWORD=@vault\n'
                              'DB_SCHEMA=Tenant_A\nusers=People\nrow_edit_grants=SpecificRows\n')
            setup = base / 'setup'
            install['configure']('mysql', config, setup, 'native')
            self.assertEqual(sorted(f.name for f in setup.iterdir()),
                             ['02-create.sql', '04-insert.sql', '05-check.sql', 'README.txt'])
            ddl = (setup / '02-create.sql').read_text()
            self.assertIn('CREATE TABLE `Tenant_A`.`People`', ddl)
            self.assertIn('appl_managed_id', ddl)
            self.assertEqual(ddl.count('CREATE TABLE '), 15)
            for file in setup.glob('*.sql'):
                self.assertNotRegex(file.read_text(), r'(?i)\b(GRANT|REVOKE|CREATE (DATABASE|ROLE|USER|PROCEDURE)|SET ROLE|innodb_tables)\b|@vault')
            hooks = base / 'hooks'
            install['configure']('mysql', config, hooks, 'native', 'Books', 'BookId')
            sql = (hooks / 'triggers.sql').read_text()
            self.assertIn('SpecificRows', sql)
            self.assertEqual(sql.count('CREATE TRIGGER'), 2)
            for table, key in [('people','id'), ('Other.Books','id'), ('Books','bad;sql'), ('appl_work_hidden',None)]:
                with self.assertRaises(ValueError):
                    install['configure']('mysql', config, base / 'bad', 'native', table, key)
            self.assertFalse((base / 'bad').exists())
            with self.assertRaises(ValueError):
                install['configure']('mysql', config, base / 'bad', 'application')

    config = """APP_USER=Corp.App
CRUD_USER=corp_writer
QUERY_USER=corp_reader
DDL_USER=Corp-DDL
APP_PASSWORD=do-not-export:$#=
DB_HOST=private.example
hr_data=employees
table_data=business
log_data=events
policy_data=policies
users=corp_users
table_registry=registry
audit_log=changes
row_permissions=old_grants
update_undo=undo_log
"""

    def generate(self, engine, base, config):
        path = base / 'names'
        path.write_text(config)
        output = base / 'sql'
        install['configure'](engine, path, output, 'native')
        self.assertEqual(path.read_text(), config)
        self.assertEqual(output.stat().st_mode & 0o777, 0o700)
        files = sorted(output.iterdir())
        self.assertEqual([p.name for p in files], ['01-accounts.sql', '02-create.sql', '03-grant.sql', '04-insert.sql', '05-check.sql', 'README.txt'])
        for file in files:
            self.assertEqual(file.stat().st_mode & 0o777, 0o600)
            for secret in ('do-not-export', 'private.example', '${', '@vault'):
                self.assertNotIn(secret, file.read_text())
            self.assertNotIn('flyway_schema_history', file.read_text())
        return [p.read_text() for p in files if p.suffix == '.sql']

    def test_dba_phases_separate_routines_privileges_and_initial_rows(self):
        for engine in ('postgres', 'mysql'):
            for layout in ('', 'DB_SCHEMA=TEST_DB\n'):
                with self.subTest(engine=engine, layout=layout), tempfile.TemporaryDirectory() as tmp:
                    config = layout + 'user_attribute_columns=FIELDS\nim_settings=SYNC_CFG\neai_settings=EAI_CFG\npolicy_lock=ACL_LOCK\n'
                    _, objects, grants, seed, checks = self.generate(engine, Path(tmp), config)
                    self.assertIn('CREATE TABLE', objects)
                    self.assertIn('CREATE TRIGGER', objects)
                    self.assertNotRegex(objects, r'(?m)^(INSERT INTO|UPDATE |GRANT (SELECT|EXECUTE|INSERT))')
                    self.assertNotRegex(grants, r'(?m)^(CREATE (TABLE|TRIGGER|FUNCTION)|INSERT INTO)')
                    self.assertIn('GRANT SELECT', grants)
                    self.assertNotIn('init_system_data', grants)
                    self.assertNotRegex(seed, r'(?m)^(GRANT|REVOKE|CREATE|ALTER|UPDATE|DELETE)')
                    self.assertEqual(seed.count('INSERT INTO '), 4 if engine == 'mysql' else 3)
                    for table in ('FIELDS', 'SYNC_CFG', 'EAI_CFG'):
                        self.assertIn(table, seed)
                        self.assertIn(table, checks)
                    self.assertEqual('ACL_LOCK' in seed, engine == 'mysql')
                    self.assertTrue(seed.endswith('COMMIT;\n'))
                    self.assertNotRegex(checks, r'(?m)^(INSERT|GRANT|REVOKE|CREATE|ALTER|UPDATE|DELETE)')

    def test_shared_accounts_are_created_once_and_receive_all_grants(self):
        for engine in ('postgres', 'mysql'):
            with self.subTest(engine=engine), tempfile.TemporaryDirectory() as tmp:
                config = ''.join(key + '=app_user\n' for key in ('APP_USER','CRUD_USER','QUERY_USER','DDL_USER'))
                roles, _, sql, _, _ = self.generate(engine, Path(tmp), config)
                self.assertEqual(roles.count('app_user'), 1)
                self.assertNotIn('default_transaction_read_only', sql)
                audit_schema = '"log_data"' if engine == 'postgres' else 'log_data'
                self.assertIn(f'GRANT INSERT ON {audit_schema}.audit_log TO ', sql)
                self.assertIn('GRANT SELECT,INSERT ON hr_data.users TO ' if engine == 'mysql'
                              else 'GRANT SELECT, INSERT ON "hr_data".users TO ', sql)
                for line in sql.splitlines():
                    if ' ON log_data.audit_log TO ' in line or ' ON "log_data".audit_log TO ' in line:
                        self.assertEqual(line.count('app_user'), 1)
                if engine == 'postgres':
                    self.assertIn('"migration_user" NOLOGIN', roles)
                else:
                    self.assertIn('GRANT SELECT,INSERT,UPDATE,DELETE ON', sql)

    def test_shared_writers_keep_query_only_login_read_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = 'app_user=writer\ncrud_user=writer\nddl_user=writer\nquery_user=reader'
            roles, _, sql, _, _ = self.generate('postgres', Path(tmp), config)
            self.assertEqual(roles.count(' LOGIN;'), 2)
            self.assertIn('ALTER ROLE "reader" IN DATABASE :"DBNAME" SET default_transaction_read_only = on', sql)
            self.assertNotIn('ALTER ROLE "writer"', sql)
        with tempfile.TemporaryDirectory() as tmp, self.assertRaisesRegex(ValueError, 'owner'):
            self.generate('postgres', Path(tmp), config + '\nmigration_user=writer')

    def test_postgres_uses_numeric_order_and_physical_names_in_functions(self):
        with tempfile.TemporaryDirectory() as tmp:
            roles, sql, grants, seed, check = self.generate('postgres', Path(tmp), self.config)
            self.assertIn('CREATE ROLE "Corp.App" LOGIN', roles)
            self.assertIn('CREATE ROLE "migration_user" NOLOGIN', roles)
            self.assertIn('ALTER TABLE init_system_data."corp_users" SET SCHEMA "employees"', sql)
            self.assertIn('DROP CONSTRAINT "old_grants_table_id_user_id_fkey"', sql)
            self.assertIn('DROP CONSTRAINT "undo_log_pkey"', sql)
            self.assertIn('INSERT INTO "policies"."registry"', sql)
            self.assertIn('ALTER ROLE "corp_reader" IN DATABASE :"DBNAME"', grants)
            self.assertNotIn('app_backup', sql)
            self.assertLess(sql.index('V9__'), sql.index('V10__'))
            self.assertIn('FROM "employees"."corp_users"', check)
            self.assertEqual(check.count('AS object_name'), 14)

    def test_mysql_uses_configured_names_in_routines_and_grants(self):
        with tempfile.TemporaryDirectory() as tmp:
            roles, sql, grants, seed, check = self.generate('mysql', Path(tmp), self.config)
            self.assertEqual(roles.count('IDENTIFIED BY RANDOM PASSWORD REQUIRE SSL'), 4)
            self.assertIn("CREATE USER 'Corp.App'@'%'", roles)
            self.assertIn("CONCAT('business/',t)", sql)
            self.assertIn('FROM `policies`.policy_lock', sql)
            self.assertIn('ON `employees`.`corp_users` FOR EACH ROW', sql)
            self.assertIn("ON `events`.`changes` TO 'Corp.App'@'%'", grants)
            self.assertNotIn('migration_user', sql)
            self.assertNotIn('GRANT ALL ON', grants)
            self.assertNotRegex(grants, r'GRANT [^;]*\bDROP\b[^;]* ON ')
            self.assertIn('GRANT CREATE,ALTER,TRIGGER,SELECT,INSERT ON ', grants)
            self.assertEqual(check.count('AS object_name'), 15)

    def test_mysql_shared_schema_dba_grants_only_to_default_roles(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = ('DB_SCHEMA=TEST_DB\nusers=CorpUsers\nAPP_USER=employee\nCRUD_USER=writer\n'
                      'QUERY_USER=reader\nDDL_USER=builder\nAPP_PASSWORD=do-not-export\n')
            files = self.generate('mysql', Path(tmp), config)
            sql = '\n'.join(files)
            for forbidden in ('appl_table_access', '@appl_access', 'WITH GRANT OPTION', 'PREPARE '):
                self.assertNotIn(forbidden, sql)
            grants = files[2]
            self.assertNotRegex(grants, r'GRANT [^;]*\bDROP\b[^;]* ON ')
            for role, login in [('app', 'employee'), ('crud', 'writer'), ('query', 'reader'), ('ddl', 'builder')]:
                self.assertIn(f"SET DEFAULT ROLE '{role}_role'@'%' TO '{login}'@'%';", grants)
                self.assertNotIn(f".* TO '{login}'", grants)
            self.assertIn("GRANT SELECT,EXECUTE ON `TEST_DB`.* TO 'query_role'@'%';", grants)
            self.assertIn(r"GRANT SELECT,EXECUTE ON `TEST\_DB`.* TO 'query_role'@'%';", grants)
            self.assertNotIn('CorpUsers', grants)
            self.assertNotIn('table_registry', grants)

    def test_business_accounts_cannot_delegate_access(self):
        for engine in ('postgres', 'mysql'):
            for config in ('', 'DB_SCHEMA=Shared\n'):
                with self.subTest(engine=engine, config=config), tempfile.TemporaryDirectory() as tmp:
                    _, _, grants, _, _ = self.generate(engine, Path(tmp), config)
                    self.assertNotIn('WITH GRANT OPTION', grants)
                    if engine == 'postgres':
                        self.assertIn('GRANT SELECT ON TABLES TO "query_user";', grants)
                        self.assertIn('GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO "crud_user";', grants)

    def test_mysql_account_tls_follows_settings_only_on_explicit_opt_out(self):
        for option, requirement in [('', 'SSL'), ('true', 'SSL'), ('false', 'NONE')]:
            with self.subTest(option=option), tempfile.TemporaryDirectory() as tmp:
                config = self.config + 'DB_POOL_SIZE=3\nDB_CONNECTION_TIMEOUT_MS=500\n'
                if option:
                    config += 'DB_SSL_ENABLED=' + option + '\n'
                roles, _, _, _, _ = self.generate('mysql', Path(tmp), config)
                self.assertEqual(roles.count('REQUIRE ' + requirement + ';'), 4)

    def test_mysql_scopes_database_grants_for_both_server_modes(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, _, sql, _, _ = self.generate('mysql', Path(tmp), 'table_data=corp_data')
            self.assertIn('IF @@GLOBAL.partial_revokes THEN', sql)
            self.assertIn('ON `corp_data`.*', sql)
            self.assertIn(r'ON `corp\_data`.*', sql)
            self.assertIn('DROP PROCEDURE `policy_data`.install_business_grants;', sql)

    def test_names_only_input_and_output_protection(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            config = 'query_user=read_only\nmigration_user=installation_owner\nusers=employees'
            files = self.generate('postgres', base, config)
            self.assertIn('"installation_owner" NOLOGIN', files[0])
            self.assertEqual(files, self.generate('postgres', base, config))
            with self.assertRaises(ValueError):
                self.generate('mysql', base, config)
            self.assertEqual(files[1], (base / 'sql/02-create.sql').read_text())

    def test_reject_untrusted_or_missing_identifiers(self):
        for entry in ['APP_USER=partial', 'query_user=bad;name', 'ddl_user=crud_user',
                      'users=x\nusers=y', 'hr_data=public', 'users=other.users',
                      "ddl_user=corp'@'%'", 'users=unknown--', 'query_user=' + 'a' * 33]:
            with self.subTest(entry=entry), tempfile.TemporaryDirectory() as tmp:
                with self.assertRaises(ValueError):
                    self.generate('mysql', Path(tmp), entry)
                self.assertFalse((Path(tmp) / 'sql').exists())
