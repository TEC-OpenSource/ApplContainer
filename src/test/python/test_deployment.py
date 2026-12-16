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

    def test_installation_layout(self):
        for arch in ('arm64', 'amd64'):
            self.package = self.base / arch
            self.prepare(arch)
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
                    self.assertIn('${DB_TLS_DIR:-./db/tls}:/etc/appl-tls:ro,z', services['application']['volumes'])
                    expected = {'application', engine} if role == 'full' else {'application'}
                    self.assertEqual(set(services), expected)
                    self.assertNotIn('ports', services.get(engine, {}))
                    self.assertNotIn('DB_BIND', (self.package / 'env.properties.example').read_text())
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
                          'image) echo "sha256:123 linux/arm64" ;;\n'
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
                edited = db.read_text().replace('DB_POOL_SIZE=8', 'DB_POOL_SIZE=5')
                db.write_text(edited)
                result = subprocess.run(command + [role], **options)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual((self.package / 'env.properties').read_text(), 'APP_PORT=9100\n')
                self.assertEqual(db.read_text(), edited)
                self.assertEqual(certificate.read_bytes(), b'test certificate')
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
                for invalid in ('DB_PORT=1', 'DB_POOL_SIZE=0', 'DB_CONNECTION_TIMEOUT_MS=249',
                                'QUERY_PASSWORD=plaintext', 'policy_data=wrong'):
                    key = invalid.split('=')[0]
                    path.write_text(re.sub('^' + key + '=.*', invalid, content, flags=re.M))
                    with self.subTest(engine=engine, key=key), self.assertRaises(ValueError):
                        credentials.check_full_properties(engine)

    def test_packaged_guides(self):
        self.prepare()
        docs = self.package / 'docs'
        self.assertEqual({p.name for p in docs.iterdir()},
                         {'installation', 'database', 'operations', 'migration', 'usage'})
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
        python.write_text('#!/bin/sh\necho "$@" >> commands\nexit 12\n')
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
            fields = calls.read_text().split()
            self.assertEqual(fields[:2], ['scripts/credentials.py', expected])
            self.assertEqual('--auto-admin' in fields, mode == 'application')
            calls.unlink()
        marker.write_text('full')
        (self.package / '.vault').mkdir()
        (self.package / '.vault/ready').touch()
        self.assertEqual(subprocess.run(command, **options).returncode, 12)
        self.assertEqual(calls.read_text().split()[1], 'check')

    def test_stop_is_scoped_to_the_selected_project_and_keeps_volumes(self):
        self.prepare()
        (self.package / 'env.properties').touch()
        provider = self.base / 'podman-compose'
        provider.write_text('#!/bin/sh\necho "$@" > commands\n')
        provider.chmod(0o700)
        options = dict(cwd=self.base, capture_output=True, text=True,
                       env=dict(os.environ, PATH=str(self.base) + os.pathsep + os.environ['PATH'],
                                COMPOSE_PROJECT_NAME='trial'))
        command = ['sh', str(self.package/'scripts/stop.sh')]
        self.assertNotEqual(subprocess.run(command, **options).returncode, 0)
        for mode in ('application', 'full'):
            (self.package/'deployment-target').write_text(mode)
            subprocess.run(command, check=True, **options)
            self.assertEqual((self.package/'commands').read_text().strip(), '--env-file env.properties -p trial -f compose.yaml stop')
            self.assertNotEqual(subprocess.run(command + ['-v'], **options).returncode, 0)

    def test_start_reuses_stopped_application(self):
        self.prepare()
        (self.package / 'env.properties').touch()
        (self.package/'deployment-target').write_text('application')
        (self.package/'db.properties').touch()
        for name, body in {
            'python3': 'exit 0',
            'podman': 'if [ "$1" = ps ] && [ -f created ]; then echo existing-id; fi',
            'podman-compose': 'echo "$@" > commands; touch created',
        }.items():
            tool = self.base / name
            tool.write_text('#!/bin/sh\n' + body + '\n')
            tool.chmod(0o700)
        options = dict(cwd=self.package, capture_output=True, text=True,
                       env=dict(os.environ, PATH=str(self.base) + os.pathsep + os.environ['PATH'],
                                COMPOSE_PROJECT_NAME='trial'))
        for expected in ('up --no-build -d', 'start'):
            subprocess.run(['sh', 'scripts/start.sh'], check=True, timeout=5, **options)
            self.assertEqual((self.package/'commands').read_text().strip(), '--env-file env.properties -p trial -f compose.yaml ' + expected)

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
