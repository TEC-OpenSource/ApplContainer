import hashlib
import json
import os
import re
import runpy
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

try:
    import yaml
except ImportError:
    yaml = None


ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'scripts'))


@unittest.skipUnless(yaml, 'Deployment tests require PyYAML on the build host')
class DeploymentTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.package = self.base / 'applcontainer'
        self.build = runpy.run_path(str(ROOT / 'scripts/package-deploy.py'))

    def prepare(self, arch='arm64'):
        tags = {name: 'localhost/applcontainer' + suffix + ':test-' + arch for name, suffix in
                [('application', ''), ('postgres', '-postgres'), ('mysql', '-mysql')]}
        self.build['prepare_installation'](self.package, tags, 'linux/' + arch)
        (self.package / 'IMAGES.txt').write_text(''.join(
            f'{tag} sha256:123 linux/{arch}\n' for tag in tags.values()))

    def installed_was(self):
        tag = 'localhost/applcontainer:1.7.0-arm64'
        image = 'a' * 64
        manifest = self.package / 'IMAGES.txt'
        manifest.write_text(f'{tag}  {image}  linux/arm64\n')
        checksum = hashlib.sha256(manifest.read_bytes()).hexdigest()
        (self.package / 'SHA256SUMS').write_text(checksum + '  IMAGES.txt\n')
        (self.package / 'compose.yaml').write_text(f'services:\n  application:\n    image: {tag}\n')
        return dict(ImageName=tag, Image=image)

    def test_installation_layout(self):
        for arch in ('arm64', 'amd64'):
            self.package = self.base / arch
            self.prepare(arch)
            for shell in (self.package / 'scripts').glob('*.sh'):
                self.assertEqual(shell.stat().st_mode & 0o777, 0o755)
            directory = self.package / 'compose'
            self.assertFalse((self.package / 'profiles').exists())
            self.assertFalse((self.package / 'db-names.properties.example').exists())
            self.assertFalse(list(self.package.rglob('.env*')))
            self.assertFalse(list(self.package.rglob('env.properties')))
            self.assertEqual(list(self.package.rglob('env.properties.example')), [self.package / 'env.properties.example'])
            self.assertFalse((self.package / 'db.properties').exists())
            self.assertNotRegex((self.package / 'db.properties.example').read_text(), r'(?m)^# [0-9]+\.')
            self.assertEqual({p.name for p in directory.iterdir()}, {'mysql', 'postgres'})
            for engine in ('mysql', 'postgres'):
                self.assertEqual({p.name for p in (directory/engine).iterdir()}, {'full.yaml', 'application.yaml'})
                for role in ('full', 'application'):
                    path = directory / engine / (role + '.yaml')
                    compose = yaml.safe_load(path.read_text())
                    services = compose['services']
                    self.assertEqual(services['application']['environment']['EXCEL_UNCOMPRESSED_LIMIT'],
                                     '${EXCEL_UNCOMPRESSED_LIMIT:-16MB}')
                    self.assertNotIn('EXCEL_UNCOMPRESSED_LIMIT', services.get(engine, {}).get('environment', {}))
                    self.assertIn('${DB_TLS_DIR:-./db/tls}:/etc/appl-tls:ro,z', services['application']['volumes'])
                    key = './im-secrets/IM_SETTINGS_KEY:/run/secrets/IM_SETTINGS_KEY:ro,z'
                    self.assertEqual(services['application']['volumes'].count(key), 1)
                    self.assertNotIn('IM_SETTINGS_KEY', services['application']['environment'])
                    self.assertNotIn(key, services.get(engine, {}).get('volumes', []))
                    self.assertFalse((self.package / 'im-secrets').exists())
                    expected = {'application', engine} if role == 'full' else {'application'}
                    self.assertEqual(set(services), expected)
                    self.assertNotIn('ports', services.get(engine, {}))
                    self.assertNotIn('DB_BIND', (self.package / 'env.properties.example').read_text())
                    if role == 'full':
                        port = '${DB_PORT:-5432}' if engine == 'postgres' else '${DB_PORT:-3306}'
                        self.assertIn(port, ' '.join(services[engine]['command']))
                        self.assertIn(port, ' '.join(services[engine]['healthcheck']['test']))
                        self.assertIn(port, services['application']['environment']['DB_URL'])
                        self.assertEqual(services[engine]['labels']['dev.applcontainer.db-port'], port)
                    for service in services.values():
                        self.assertNotIn('build', service)
                        self.assertEqual(service['platform'], 'linux/' + arch)
                        self.assertEqual(service['pull_policy'], 'never')
                        self.assertFalse(any(k.endswith('_PASSWORD') for k in service['environment']))

    def test_selection_loads_only_required_images(self):
        # Exercise the packaged command and its marker files without loading images into the host.
        podman = self.base / 'podman'
        podman.write_text('#!/bin/sh\ncase "$1" in\n'
                          'load) basename "$3" >> loads ;;\n'
                          'image) case "$5" in *-mysql:*) name=mysql;; *-postgres:*) name=postgres;; *) name=application;; esac\n'
                          '       grep -qx "$name.oci.tar" loads 2>/dev/null || exit 125\n'
                          '       echo "sha256:123 linux/arm64" ;;\n'
                          '*) exit 1 ;;\nesac\n')
        podman.chmod(0o700)
        for engine in ('mysql', 'postgres'):
            for role in ('FULL', 'Application'):
                self.package = self.base / (engine + role)
                self.prepare()
                command = [sys.executable, '-B', 'scripts/select-install.py', engine]
                options = dict(cwd=self.package, capture_output=True, text=True,
                               env=dict(os.environ, PATH=str(self.base) + os.pathsep + os.environ['PATH']))
                for invalid in ('database', 'combined'):
                    self.assertNotEqual(subprocess.run(command + [invalid], **options).returncode, 0)
                self.assertFalse((self.package / 'loads').exists())
                result = subprocess.run(command + [role], **options)
                self.assertEqual((self.package / 'env.properties').read_bytes(), (self.package / 'env.properties.example').read_bytes())
                self.assertEqual((self.package / 'env.properties').stat().st_mode & 0o777, 0o600)
                self.assertFalse((self.package / '.env').exists())
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertTrue((self.package / 'db/tls').is_dir())
                self.assertFalse((self.package / 'db-tls').exists())
                self.assertFalse((self.package / 'db/dba').exists())
                for hint in ('python3 scripts/configure-db.py', 'db/dba/', 'db/tls/', '05-check.sql'):
                    self.assertEqual(hint in result.stdout, role == 'Application')
                db = self.package / 'db.properties'
                self.assertEqual(db.stat().st_mode & 0o777, 0o600)
                for key in ('APP', 'CRUD', 'QUERY', 'DDL'):
                    self.assertRegex(db.read_text(), rf'\n# [^\n]+\n{key}_USER=[^\n]+\n{key}_PASSWORD=')
                if role == 'FULL':
                    self.assertIn('# Flyway 시스템 테이블 설치 및 구조 변경\nMIGRATION_USER=@vault', db.read_text())
                    values = dict(line.split('=', 1) for line in db.read_text().splitlines()
                                  if line and not line.startswith('#'))
                    self.assertEqual(values['DB_HOST'], engine)
                    self.assertEqual(values['DB_PORT'], '5432' if engine == 'postgres' else '3306')
                    self.assertEqual(values['DB_NAME'], 'applcontainer' if engine == 'postgres' else '')
                    self.assertEqual(values['DB_SSL_MODE'], 'prefer' if engine == 'postgres' else 'REQUIRED')
                    for key in ('APP', 'CRUD', 'QUERY', 'DDL', 'MIGRATION'):
                        self.assertEqual(values[key + '_USER'], '@vault')
                        self.assertEqual(values[key + '_PASSWORD'], '@vault')
                    for key in ('table_data', 'hr_data', 'policy_data', 'log_data', 'users', 'table_registry'):
                        self.assertEqual(values[key], key)
                else:
                    for key in ('APP_USER', 'CRUD_USER', 'QUERY_USER', 'DDL_USER'):
                        self.assertIn(f'{key}={key.lower()}\n', db.read_text())
                    self.assertNotIn('MIGRATION_USER=', db.read_text())
                    self.assertEqual(db.read_bytes(), (self.package / 'db.properties.example').read_bytes())
                expected = ['application.oci.tar']
                if role == 'FULL':
                    expected.append(engine + '.oci.tar')
                self.assertEqual((self.package / 'loads').read_text().splitlines(), expected)
                self.assertEqual((self.package / 'deployment-target').read_text().strip(), role.lower())
                original = self.package / 'compose' / engine / (role.lower() + '.yaml')
                self.assertEqual((self.package / 'compose.yaml').read_bytes(), original.read_bytes())
                certificate = self.package / 'db/tls' / ('ca.pem' if engine == 'postgres' else 'ca.jks')
                certificate.write_bytes(b'test certificate')
                if role == 'Application':
                    generate = [sys.executable, '-B', 'scripts/configure-db.py']
                    subprocess.run(generate, check=True, **options)
                    self.assertEqual({p.name for p in (self.package / 'db/dba').iterdir()},
                                     {'01-accounts.sql', '02-create.sql', '03-grant.sql', '04-insert.sql', '05-check.sql', 'README.txt'})
                    self.assertFalse((self.package / 'db-dba').exists())
                (self.package / 'env.properties').write_text('APP_PORT=9100\n')
                compose = self.package / 'compose.yaml'
                compose.write_text(compose.read_text() + '# local\n')
                edited = db.read_text().replace('DB_POOL_SIZE=8', 'DB_POOL_SIZE=5')
                db.write_text(edited)
                result = subprocess.run(command + [role], **options)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual((self.package / 'env.properties').read_text(), 'APP_PORT=9100\n')
                self.assertEqual(db.read_text(), edited)
                self.assertEqual(certificate.read_bytes(), b'test certificate')
                self.assertTrue(compose.read_text().endswith('# local\n'))
                if role != 'FULL':
                    expected *= 2
                alternative = 'full' if role == 'Application' else 'application'
                self.assertNotEqual(subprocess.run(command + [alternative], **options).returncode, 0)
                self.assertEqual((self.package / 'loads').read_text().splitlines(), expected)

    def test_full_checks_db_settings_before_creating_secrets(self):
        self.prepare()
        import credentials
        from unittest.mock import patch
        with patch.object(credentials, 'ROOT', self.package):
            for engine in ('postgres', 'mysql'):
                content = credentials.full_properties(engine)
                path = self.package / 'db.properties'
                path.write_text(content.replace('DB_POOL_SIZE=8', 'DB_POOL_SIZE=5'))
                credentials.check_full_properties(engine)
                path.write_text(re.sub('^DB_PORT=.*', 'DB_PORT=35432', content, flags=re.M))
                self.assertEqual(credentials.check_full_properties(engine), '35432')
                fixed = [key + '=wrong' for key in re.findall(r'^([a-zA-Z_]+)=', content, re.M)
                         if key not in {'DB_PORT', *credentials.POOL_FIELDS}]
                for invalid in ('DB_PORT=0', 'DB_PORT=65536', 'DB_PORT=123:234', 'DB_PORT=+1000',
                                'DB_POOL_SIZE=0', 'DB_CONNECTION_TIMEOUT_MS=249', *fixed):
                    key = invalid.split('=')[0]
                    path.write_text(re.sub('^' + key + '=.*', invalid, content, flags=re.M))
                    with self.subTest(engine=engine, key=key), self.assertRaises(ValueError):
                        credentials.check_full_properties(engine)

    def test_full_port_prompts_and_saved_settings(self):
        import credentials
        from unittest.mock import patch
        with patch('builtins.input', side_effect=['0', '65536', '9100', '']), patch('sys.stderr'):
            web = credentials.prompt_port('웹 접속 포트', 'APP_PORT', '8080')
            db = credentials.prompt_port('내부 DB 포트', 'DB_PORT', '15432')
        self.assertEqual((web, db), ('9100', '15432'))
        path = self.base / 'env.properties'
        path.write_text('APP_PORT=8080\nAPP_BIND=127.0.0.1\n')
        credentials.save_port(path, 'APP_PORT', web)
        self.assertEqual(path.read_text(), 'APP_PORT=9100\nAPP_BIND=127.0.0.1\n')
        with patch.object(credentials, 'atomic') as write:
            credentials.save_port(path, 'APP_PORT', web)
            write.assert_not_called()

    def test_full_reset_removes_only_verified_containers(self):
        from unittest.mock import Mock, patch
        self.prepare()
        command = ['sh', 'scripts/reset.sh']
        for marker, args in (('application', []), ('full', ['-v'])):
            (self.package / 'deployment-target').write_text(marker)
            result = subprocess.run(command + args, cwd=self.package, capture_output=True)
            self.assertEqual(result.returncode, 2)
        service = runpy.run_path(str(ROOT / 'scripts/full-service.py'))
        current = {name: {'Id': name + '-id', 'State': {'Running': True}}
                   for name in ('application', 'postgres')}
        calls = []
        check = Mock()
        with patch.dict(service['stop'].__globals__, containers=lambda *_: current,
                        check_volume=check, podman=lambda *args: calls.append(args)), patch('builtins.print'):
            service['stop']('trial', 'postgres', reset=True)
            self.assertEqual(calls, [('stop', 'application-id'), ('stop', 'postgres-id'),
                                     ('rm', 'application-id'), ('rm', 'postgres-id')])
            calls.clear()
            check.side_effect = ValueError('volume mismatch')
            with self.assertRaises(ValueError):
                service['stop']('trial', 'postgres', reset=True)
            self.assertFalse(calls)
            current.clear()
            service['stop']('trial', 'postgres', reset=True)
            self.assertFalse(calls)

    def test_packaged_tools_are_all_accounted_for(self):
        self.prepare()
        upgrade = runpy.run_path(str(ROOT / 'scripts/upgrade.py'))
        names = {str(p.relative_to(self.package)) for p in (self.package / 'scripts').iterdir()}
        self.assertEqual(names, {*upgrade['HOST_TOOLS'], 'scripts/start-service.sh'})

    def test_packaged_guides(self):
        self.prepare()
        self.assertEqual({p.name for p in (self.package / 'docs').iterdir()}, {'guide'})
        docs = self.package / 'docs/guide'
        examples = self.package / 'example'
        index = (docs / 'example/README.md').read_text()
        for folder in examples.iterdir():
            if not folder.is_dir():
                continue
            self.assertIn(f'({folder.name}.md)', index)
            guide = (docs / 'example' / (folder.name + '.md')).read_text()
            self.assertTrue(list(folder.glob('*.sql')), folder.name)
            for file in folder.iterdir():
                self.assertIn(f'(../../../example/{folder.name}/{file.name})', guide, str(file))
        self.assertEqual({p.name for p in docs.iterdir()},
                         {'installation', 'database', 'operations', 'migration', 'usage', 'example'})
        readme = (self.package / 'README.txt').read_text()
        for engine in ('mysql', 'postgres'):
            for role in ('full', 'application'):
                self.assertIn('select-install.py ' + engine + ' ' + role, readme)
        for path in [self.package / 'README.txt', *docs.rglob('*.txt'), *docs.rglob('*.md')]:
            self.assertNotIn('SPLIT-INSTALL', path.name + path.read_text())
            if path.suffix == '.md':
                for link in re.findall(r'\]\(([^)]+)\)', path.read_text()):
                    if '://' not in link and not link.startswith('#'):
                        self.assertTrue((path.parent / link.split('#')[0]).is_file(), f'{path.name} -> {link}')
                continue
            for link in re.findall(r'(?:(?:docs|example)/[\w/-]+|[A-Z][A-Z0-9-]*)\.(?:md|txt)', path.read_text(), re.ASCII):
                directory = self.package if link.startswith(('docs/', 'example/')) or link in ('README.txt', 'IMAGES.txt') else path.parent
                self.assertTrue((directory / link).is_file(), f'{path.name} -> {link}')

    def test_dba_guide_survives_script_only_upgrade(self):
        self.prepare()
        docs = self.package / 'docs'
        configure = runpy.run_path(str(self.package / 'scripts/configure-db.py'))
        names = configure['default_names']()
        guide = configure['native_guide']
        expected = {engine: guide(engine, names) for engine in ('postgres', 'mysql')}
        (docs / 'guide/installation').rename(docs / 'installation')
        (docs / 'guide').rename(self.base / 'other-guides')
        for engine, content in expected.items():
            self.assertEqual(guide(engine, names), content)

    def test_external_database_setup_in_package(self):
        self.prepare()
        command = [sys.executable, '-B', 'scripts/configure-db.py']
        for engine in ('postgres', 'mysql'):
            (self.package / 'deployment-engine').write_text(engine)
            target = self.package / 'deployment-target'
            target.write_text('full')
            opts = dict(cwd=self.package, capture_output=True, text=True)
            self.assertNotEqual(subprocess.run(command, **opts).returncode, 0)
            target.write_text('application')
            config = self.package / 'db.properties'
            content = (self.package / 'db.properties.example').read_text()
            content = content.replace('APP_USER=app_user', 'APP_USER=TESTDB')
            content = content.replace('policy_data=policy_data', 'policy_data=ACL')
            content = content.replace('table_registry=table_registry', 'table_registry=TAB_INFO')
            content = content.replace('policy_lock=policy_lock', 'policy_lock=ACL_LOCK')
            content = content.replace('im_settings=im_settings', 'im_settings=SYNC_CONFIG')
            config.write_text(content)
            other = 'mysql' if engine == 'postgres' else 'postgres'
            self.assertNotEqual(subprocess.run(command + [other], **opts).returncode, 0)
            output = self.base / engine
            result = subprocess.run(command + ['--output', str(output)], **opts)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(config.read_text(), content)
            self.assertEqual({p.name for p in output.iterdir()},
                             {'01-accounts.sql', '02-create.sql', '03-grant.sql', '04-insert.sql', '05-check.sql', 'README.txt'})
            self.assertIn('TESTDB', (output / '01-accounts.sql').read_text())
            quote = '"' if engine == 'postgres' else '`'
            self.assertIn(f'{quote}ACL{quote}.{quote}TAB_INFO{quote}', (output / '05-check.sql').read_text())
            checks = (output / '05-check.sql').read_text().splitlines()
            required = [line for line in checks if 'AS required_id_1' in line]
            self.assertEqual(len(required), 3 if engine == 'mysql' else 2)
            self.assertTrue(all('id=1' in line and "'MISSING'" in line for line in required))
            self.assertTrue(any('SYNC_CONFIG' in line for line in required))
            self.assertEqual(any('`ACL`.`ACL_LOCK`' in line for line in required), engine == 'mysql')
            self.assertIn('05-check.sql', result.stdout)
            guide = (output / 'README.txt').read_text()
            self.assertIn('required_id_1', guide)
            self.assertIn('im_settings=hr_data.SYNC_CONFIG', guide)
            self.assertEqual('policy_lock=ACL.ACL_LOCK' in guide, engine == 'mysql')
            self.assertIn('WAS 담당자에게 회신', guide)
            for sql in output.glob('*.sql'):
                self.assertIn(sql.name, guide)
                self.assertTrue(sql.read_text().startswith('-- ' + sql.name + ' | '))
            self.assertIn('-- im_settings | ', (output / '05-check.sql').read_text())
            self.assertIn('SYNC_CONFIG' + quote + '(id) VALUES(1)', (output / '04-insert.sql').read_text())
            self.assertIn('psql' if engine == 'postgres' else 'mysql', guide)
            self.assertIn('APP_USER=TESTDB', guide)
            self.assertIn('policy_data=ACL', guide)
            self.assertNotIn('_PASSWORD=', guide)
            self.assertEqual('migration_user (NOLOGIN)' in guide, engine == 'postgres')

    def test_first_start_uses_the_selected_installation_mode(self):
        self.prepare()
        python = self.base / 'python3'
        python.write_text('#!/bin/sh\necho "$@" >> commands\n[ "$1" = scripts/full-service.py ] || exit 12\n')
        python.chmod(0o700)
        options = dict(cwd=self.package, capture_output=True, text=True,
                       env=dict(os.environ, PATH=str(self.base) + os.pathsep + os.environ['PATH']))
        command = ['sh', 'scripts/start.sh']
        calls = self.package / 'commands'
        marker = self.package / 'deployment-target'
        for mode, args, expected in [('full', [], 'init'), ('application', [], 'apply-file'),
                                     ('application', ['--initial-admin'], 'apply-file')]:
            marker.write_text(mode)
            if mode == 'application':
                (self.package / 'db.properties').touch()
            self.assertEqual(subprocess.run(command + args, **options).returncode, 12)
            lines = calls.read_text().splitlines()
            self.assertEqual(lines.pop(0).split()[:2], ['scripts/full-service.py', 'check'])
            fields = lines[0].split()
            self.assertEqual(fields[:2], ['scripts/credentials.py', expected])
            self.assertEqual('--auto-admin' in fields, mode == 'application')
            calls.unlink()
        marker.write_text('full')
        (self.package / '.vault').mkdir()
        (self.package / '.vault/ready').touch()
        self.assertEqual(subprocess.run(command, **options).returncode, 12)
        self.assertEqual(calls.read_text().splitlines()[-1].split()[:2], ['scripts/credentials.py', 'check'])

    def test_stop_is_scoped_to_the_selected_project_and_keeps_volumes(self):
        self.prepare()
        options = dict(cwd=self.base, capture_output=True, text=True,
                       env=dict(os.environ, PATH=str(self.base) + os.pathsep + os.environ['PATH'],
                                COMPOSE_PROJECT_NAME='trial'))
        command = ['sh', str(self.package/'scripts/stop.sh')]
        self.assertNotEqual(subprocess.run(command, **options).returncode, 0)
        (self.package/'deployment-engine').write_text('postgres')
        podman = self.base / 'podman'
        podman.write_text('#!/bin/sh\necho "$@" >> calls\n')
        podman.chmod(0o700)
        for target in ('application', 'full'):
            (self.package/'deployment-target').write_text(target)
            subprocess.run(command, check=True, **options)
            self.assertNotEqual(subprocess.run(command + ['-v'], **options).returncode, 0)
            calls = (self.package/'calls').read_text().splitlines()
            self.assertEqual(len(calls), 2)
            self.assertTrue(all(line.startswith('ps ') and 'project=trial' in line for line in calls))
            (self.package/'calls').unlink()

    def was_container(self, settings):
        env = [f'{key}={value}' for key, value in settings.items() if key not in ('APP_PORT', 'APP_BIND')]
        binding = {'HostPort': settings['APP_PORT'], 'HostIp': settings['APP_BIND']}
        return {'Config': {'Env': env, 'Labels': {'com.docker.compose.service': 'application'}},
                'HostConfig': {'PortBindings': {'8080/tcp': [binding]}}, 'State': {'Running': True}}

    def test_full_reuses_only_complete_matching_containers(self):
        service = runpy.run_path(str(ROOT / 'scripts/full-service.py'))
        needs_creation = service['needs_creation']
        settings = dict(service['WAS_DEFAULTS'], APP_PORT='9100', DB_POOL_SIZE='8', DB_CONNECTION_TIMEOUT_MS='10000')
        current = {'application': self.was_container(settings)}
        self.assertTrue(needs_creation(current, 'postgres', '5432', settings))
        current['postgres'] = {'Config': {'Labels': {}}}
        self.assertFalse(needs_creation(current, 'postgres', '5432', settings))
        for key in settings:
            with self.subTest(key=key):
                changed = {**settings, key: 'different'}
                self.assertTrue(needs_creation(current, 'postgres', '5432', changed))
                self.assertEqual(service['changed_settings'](current['application'], changed), [key])
        self.assertTrue(needs_creation(current, 'postgres', '35432', settings))
        current['postgres']['Config']['Labels']['dev.applcontainer.db-port'] = '35432'
        self.assertFalse(needs_creation(current, 'postgres', '35432', settings))

    def test_existing_was_uses_uncompressed_default_until_configured(self):
        import credentials
        from unittest.mock import patch
        self.prepare()
        service = runpy.run_path(str(ROOT / 'scripts/full-service.py'))
        defaults = service['WAS_DEFAULTS']
        current = self.was_container({k: v for k, v in defaults.items() if k != 'EXCEL_UNCOMPRESSED_LIMIT'})
        self.assertFalse(service['changed_settings'](current, defaults))
        (self.package / 'env.properties').write_text('EXCEL_UNCOMPRESSED_LIMIT=64MB\n')
        with patch.object(credentials, 'ROOT', self.package):
            expected = service['was_settings']()
        self.assertEqual(expected['EXCEL_UNCOMPRESSED_LIMIT'], '64MB')
        self.assertEqual(service['changed_settings'](current, expected), ['EXCEL_UNCOMPRESSED_LIMIT'])
        for path in (self.package / 'compose').glob('*/*.yaml'):
            original = path.read_text()
            legacy = ''.join(line for line in original.splitlines(True) if credentials.EXCEL_LIMIT_ENTRY not in line)
            updated = credentials.with_was_settings(legacy)
            self.assertEqual(yaml.safe_load(updated), yaml.safe_load(original))
            self.assertEqual(credentials.with_was_settings(updated), updated)
            custom = original.replace(credentials.EXCEL_LIMIT_ENTRY, 'EXCEL_UNCOMPRESSED_LIMIT: 32MB')
            self.assertEqual(credentials.with_was_settings(custom), custom)

    def test_application_recreates_only_stopped_was_for_setting_changes(self):
        from unittest.mock import patch
        self.prepare()
        service = runpy.run_path(str(ROOT / 'scripts/full-service.py'))
        defaults = service['WAS_DEFAULTS']
        self.assertEqual(defaults, dict(line.split('=', 1) for line in
                                      (self.package/'env.properties.example').read_text().splitlines()))
        for key in defaults:
            current = {'application': dict(self.was_container(defaults), Id='was')}
            settings = {**defaults, key: 'changed'}
            calls = []
            with self.subTest(key=key), patch.dict(service['start_application'].__globals__,
                    startup_project=lambda *_: (current, False), was_settings=lambda: settings,
                    containers=lambda *_: {'application': self.was_container(settings)},
                    podman=lambda *args: calls.append(args)), patch('subprocess.run') as run, patch('builtins.print'):
                with self.assertRaisesRegex(ValueError, 'stop.sh'):
                    service['start_application']('trial')
                self.assertFalse(calls)
                run.assert_not_called()
                current['application']['State']['Running'] = False
                service['start_application']('trial')
                self.assertEqual(calls, [('rm', 'was')])
                self.assertEqual(run.call_args[0][0][-3:], ['up', '--no-build', '-d'])

    def test_application_rejects_stale_settings_or_failed_start(self):
        from unittest.mock import patch
        service = runpy.run_path(str(ROOT / 'scripts/full-service.py'))
        defaults = service['WAS_DEFAULTS']
        item = self.was_container(defaults)
        with patch.dict(service['start_application'].__globals__, startup_project=lambda *_: ({}, False),
                        was_settings=lambda: defaults, containers=lambda *_: {'application': item}), \
                patch('subprocess.run'):
            item['State']['Running'] = False
            with self.assertRaisesRegex(ValueError, 'WAS 기동에 실패'):
                service['start_application']('trial')
            item['State']['Running'] = True
            item['HostConfig']['PortBindings'] = {}
            with self.assertRaisesRegex(ValueError, 'APP_PORT'):
                service['start_application']('trial')

    def test_full_refuses_unrelated_mount_or_volume(self):
        from unittest.mock import patch
        service = runpy.run_path(str(ROOT / 'scripts/full-service.py'))
        other = '[{"Config":{"Labels":{"com.docker.compose.service":"postgres"}},"Mounts":[]}]'
        with patch('subprocess.check_output', side_effect=['id', 'id', other]):
            with self.assertRaisesRegex(ValueError, '설치 경로'):
                service['containers']('trial', 'postgres')
        with self.assertRaisesRegex(ValueError, '기존 DB 볼륨'):
            service['check_volume']('trial', 'postgres', {'postgres': {'Mounts': []}})

    def test_application_checks_existing_mounts_before_applying_credentials(self):
        self.prepare()
        image = self.installed_was()
        (self.package / '.install-state.json').write_text(json.dumps({
            'project': 'trial', 'target': 'application', 'database': 'mysql', 'directory': str(self.package.resolve())}))
        for name, value in [('deployment-target', 'application'), ('deployment-engine', 'mysql'),
                            ('db.properties', '')]:
            (self.package / name).write_text(value)
        podman = self.base / 'podman'
        podman.write_text('#!/bin/sh\ncase "$1" in\n'
                          'ps) echo existing-id ;;\n'
                          'container) cat inspect.json ;;\n'
                          '*) echo "$1" >> unexpected; exit 1 ;;\nesac\n')
        podman.chmod(0o700)
        options = dict(cwd=self.package, capture_output=True, text=True,
                       env=dict(os.environ, COMPOSE_PROJECT_NAME='trial', PATH=str(self.base) + os.pathsep + os.environ['PATH']))
        paths = {'/run/appl-key.pem': '.keys/application/private.pem',
                 '/run/appl-vault': '.vault/application', '/opt/appl-scripts': 'scripts'}
        self.package = self.package.resolve()
        for changed in [None, *paths]:
            mounts = [{'Destination': dest, 'Source': str(
                (self.base / 'previous' if dest == changed else self.package) / path)}
                      for dest, path in paths.items()]
            item = {'Config': {'Labels': {'com.docker.compose.service': 'application'}}, 'Mounts': mounts, **image}
            (self.package / 'inspect.json').write_text(json.dumps([item]))
            if changed is None:
                subprocess.run([sys.executable, 'scripts/full-service.py', 'check', 'trial'], check=True, **options)
                continue
            result = subprocess.run(['sh', 'scripts/start.sh'], **options)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(str(self.base / 'previous' / paths[changed]), result.stderr)
            self.assertIn(str(self.package / paths[changed]), result.stderr)
            self.assertFalse((self.package / 'unexpected').exists())
            self.assertFalse((self.package / '.vault').exists())

    def test_move_recreates_only_the_selected_services(self):
        from unittest.mock import patch
        service = runpy.run_path(str(ROOT / 'scripts/full-service.py'))
        for engine in (None, 'mysql', 'postgres'):
            with self.subTest(engine=engine):
                current = {'application': dict(self.was_container(service['WAS_DEFAULTS']), Id='was')}
                expected = [('stop', 'was'), ('rm', 'was')]
                if engine:
                    current[engine] = {'Id': 'db', 'State': {'Running': True}}
                    expected = [('stop', 'was'), ('stop', 'db'), ('rm', 'was'), ('rm', 'db')]
                updated = {key: {'Id': 'new-' + value['Id'], 'State': {'Running': False}}
                           for key, value in current.items()}
                calls = []
                updated['application'].update(self.was_container(service['WAS_DEFAULTS']))
                updated['application']['State']['Running'] = engine is None
                port = '3306' if engine == 'mysql' else '5432'
                with patch.dict(service['start'].__globals__,
                                startup_project=lambda *_: (current, True), containers=lambda *_: updated,
                                check_full_properties=lambda *_: port, was_settings=lambda **_: service['WAS_DEFAULTS'],
                                needs_creation=lambda *_: False, check_volume=lambda *_: None,
                                podman=lambda *args: calls.append(args)), patch('builtins.print'), \
                        patch('subprocess.run') as run:
                    run.return_value.returncode = 0
                    if engine:
                        service['start']('trial', engine)
                        expected.extend([('start', 'new-db'), ('start', 'new-was')])
                    else:
                        service['start_application']('trial')
                    self.assertEqual(calls, expected)
                    self.assertEqual(run.call_args_list[0][0][0], [
                        'sh', 'scripts/compose.sh', '-p', 'trial', '-f', 'compose.yaml', 'up', '--no-build',
                        '--no-start' if engine else '-d'])

    def test_move_checks_original_installation_before_stopping_services(self):
        from unittest.mock import patch
        self.prepare()
        root = self.package.resolve()
        old = root.parent / 'previous'
        for file, content in [('deployment-engine', 'postgres'), ('compose.yaml', 'services: {}'),
                              ('env.properties', ''), ('db.properties', ''), ('.vault/ready', 'application\n')]:
            path = root / file
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content)
        for name in ('.keys/application/private.pem', '.vault/application/secrets.cms'):
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()
        service = runpy.run_path(str(ROOT / 'scripts/full-service.py'))
        labels = {'com.docker.compose.project': 'trial', 'com.docker.compose.project.working_dir': str(old)}
        app = {'Config': {'Labels': labels}, 'ImageName': 'localhost/applcontainer:test-arm64', 'Image': '123'}
        current = {'application': app}
        with patch.dict(service['startup_project'].__globals__, ROOT=root, VAULT=root / '.vault',
                        inspect_project=lambda *_: (current, old)):
            check = service['startup_project']
            self.assertEqual(check('trial', None), (current, True))
            old.mkdir()
            with self.assertRaisesRegex(ValueError, '이전 설치 경로'):
                check('trial', None)
            old.rmdir()
            with patch.dict(labels, {'com.docker.compose.project': 'other'}):
                with self.assertRaisesRegex(ValueError, 'Compose'):
                    check('trial', None)
            with patch.dict(app, {'Image': 'different'}):
                with self.assertRaisesRegex(ValueError, '이미지'):
                    check('trial', None)
            state = root / '.install-state.json'
            state.write_text(json.dumps(service['installation']('trial', None, old)))
            self.assertEqual(check('trial', None), (current, True))
            with self.assertRaisesRegex(ValueError, '프로젝트 이름'):
                check('other', None)
            state.write_text(json.dumps(service['installation']('trial', None, root)))
            with self.assertRaisesRegex(ValueError, '설치 기록'):
                check('trial', None)
            state.unlink()
            (root / '.keys/application/private.pem').unlink()
            with self.assertRaisesRegex(ValueError, '기존 키'):
                check('trial', None)

    def test_start_reuses_stopped_application(self):
        self.prepare()
        (self.package / 'env.properties').touch()
        (self.package/'deployment-target').write_text('application')
        (self.package/'deployment-engine').write_text('postgres')
        (self.package/'db.properties').touch()
        (self.package/'.vault').mkdir()
        mounts = [{'Destination': dest, 'Source': str(self.package / path)} for dest, path in [
            ('/run/appl-key.pem', '.keys/application/private.pem'),
            ('/run/appl-vault', '.vault/application'), ('/opt/appl-scripts', 'scripts')]]
        service = runpy.run_path(str(ROOT / 'scripts/full-service.py'))
        item = dict(self.was_container(service['WAS_DEFAULTS']), Mounts=mounts, **self.installed_was())
        (self.package/'inspect.json').write_text(json.dumps([item]))
        for name, body in {
            'python3': f'if [ "$1" != scripts/credentials.py ]; then exec "{sys.executable}" "$@"; fi',
            'podman': 'if [ "$1" = ps ] && [ -f created ]; then echo existing-id; fi\n'
                      'if [ "$1" = container ]; then cat inspect.json; fi',
            'podman-compose': 'echo "$@" > commands; touch created',
        }.items():
            tool = self.base / name
            tool.write_text('#!/bin/sh\n' + body + '\n')
            tool.chmod(0o700)
        options = dict(cwd=self.package, capture_output=True, text=True,
                       env=dict(os.environ, PATH=str(self.base) + os.pathsep + os.environ['PATH'],
                                COMPOSE_PROJECT_NAME='trial'))
        for expected in ('up --no-build -d', 'start'):
            subprocess.run(['./scripts/start.sh'], check=True, timeout=5, **options)
            self.assertEqual((self.package/'commands').read_text().strip(), '--env-file env.properties -p trial -f compose.yaml ' + expected)
        (self.package / 'commands').unlink()
        item['ImageName'] = 'localhost/applcontainer:1.6.0-arm64'
        (self.package / 'inspect.json').write_text(json.dumps([item]))
        result = subprocess.run(['./scripts/start.sh'], timeout=5, **options)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('1.6.0-arm64', result.stderr)
        self.assertFalse((self.package / 'commands').exists())

    def test_compose_and_credentials_use_the_same_settings(self):
        import credentials
        from unittest.mock import patch
        self.prepare()
        provider = self.base / 'podman-compose'
        provider.write_text('#!/bin/sh\necho "$@"\n')
        provider.chmod(0o700)
        options = dict(cwd=self.package, capture_output=True, text=True,
                       env=dict(os.environ, PATH=str(self.base) + os.pathsep + os.environ['PATH']))
        command = ['sh', 'scripts/compose.sh']
        self.assertNotEqual(subprocess.run(command + ['ps'], **options).returncode, 0)
        with patch.object(credentials, 'ROOT', self.package):
            for name, port in [('.env', '8200'), ('env.properties', '8300')]:
                (self.package / name).write_text('APP_PORT=' + port + '\n')
                result = subprocess.run(command + ['ps'], check=True, **options)
                self.assertEqual(result.stdout.strip(), '--env-file ' + name + ' ps')
                self.assertEqual(credentials.read_settings({'APP_PORT'}), {'APP_PORT': port})
        override = ['--env-file', 'env.mysql.properties', 'ps']
        result = subprocess.run(command + override, check=True, **options)
        self.assertEqual(result.stdout.split(), override)

    def test_database_only_marker_is_rejected(self):
        self.prepare()
        (self.package / 'deployment-target').write_text('database\n')
        for command in (['sh', 'scripts/start.sh'], [sys.executable, '-B', 'scripts/credentials.py', 'init']):
            result = subprocess.run(command, cwd=self.package, text=True, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('installation directory', result.stderr)
        self.assertFalse((self.package / '.vault').exists())
