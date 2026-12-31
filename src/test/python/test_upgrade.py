import hashlib
import io
import json
import os
import runpy
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'scripts'))
import credentials

upgrade = runpy.run_path(str(ROOT / 'scripts/upgrade.py'))


class UpgradeTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve() / 'installed'
        self.package = Path(temp.name).resolve() / 'incoming'
        for directory, version in ((self.root, '1.3.0'), (self.package, '1.4.0')):
            self.package_files(directory, version)
        self.old = self.record(self.root)
        self.new = self.record(self.package)
        self.app = {
            'Name': 'trial_application_1', 'Id': 'old', 'Image': self.old[1],
            'Config': {'CreateCommand': ['podman', 'run', '--name=trial_application_1', '-d',
                                          '--requires=trial_postgres_1', '-p', '127.0.0.1:9100:8080', self.old[0]],
                       'Entrypoint': upgrade['ENTRYPOINT']},
            'State': {'Running': True}
        }

    def package_files(self, directory, version):
        tag = 'localhost/applcontainer:' + version + '-arm64'
        files = {
            **{name: '# ' + version + '\n' for name in upgrade['HOST_TOOLS']},
            'archives/application.oci.tar': version,
            'scripts/start-service.sh': 'start',
            'db/migration/postgresql/V1.sql': 'schema',
            'db/migration/mysql/V1.sql': 'schema',
            'compose/postgres/full.yaml': '  image: database\n  image: ' + tag + '\n',
            'IMAGES.txt': f'{tag}  {hashlib.sha256(version.encode()).hexdigest()}  linux/arm64\nDB image\n',
        }
        checks = []
        for name, content in files.items():
            path = directory / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content)
            checks.append(upgrade['digest'](path) + '  ' + name)
        (directory / 'SHA256SUMS').write_text('\n'.join(checks) + '\n')
        (directory / 'compose.yaml').write_text(files['compose/postgres/full.yaml'])
        (directory / 'deployment-target').write_text('full\n')
        (directory / 'deployment-engine').write_text('postgres\n')
        (directory / '.vault').mkdir(exist_ok=True)
        (directory / '.vault/ready').write_text('application\npostgres\n')

    def record(self, directory):
        return upgrade['application'](directory, upgrade['checksums'](directory))

    def download(self, folder):
        folder.mkdir(parents=True, exist_ok=True)
        version = upgrade['TAG'].fullmatch(self.record(self.package)[0])[1]
        path = folder / f'applcontainer-{version}-linux-arm64.tar'
        with tarfile.open(path, 'w') as archive:
            for name in (*upgrade['checksums'](self.package), 'SHA256SUMS'):
                archive.add(self.package / name, 'applcontainer/' + name)
        checksum = path.with_name(path.name + '.sha256')
        checksum.write_text(upgrade['digest'](path) + '  ' + path.name + '\n')
        return path, checksum

    def update_file(self, directory, name, content):
        path = directory / name
        path.write_text(content)
        sums = upgrade['checksums'](directory)
        sums[name] = upgrade['digest'](path)
        (directory / 'SHA256SUMS').write_text(''.join(f'{value}  {key}\n' for key, value in sums.items()))

    def test_scripts_only_without_restarting_was(self):
        self.package_files(self.package, '1.3.0')
        for name in ('scripts/start.sh', 'scripts/full-service.py', 'scripts/upgrade.py'):
            self.update_file(self.package, name, '# patched\n')
        (self.root / 'scripts/start.sh').write_text('# patched\n')
        (self.root / 'scripts/full-service.py').chmod(0o750)
        (self.root / 'scripts/custom.sh').write_text('custom')
        (self.root / 'db.properties').write_text('DB_PORT=3333')
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: True, podman=self.fail), patch('builtins.print'):
            upgrade['upgrade'](self.root, self.package)
            self.assertEqual((self.root / 'scripts/full-service.py').stat().st_mode & 0o777, 0o750)
            for name in upgrade['HOST_TOOLS']:
                if name.endswith('.sh'):
                    self.assertTrue(os.access(self.root / name, os.X_OK))
            self.assertEqual((self.root / 'scripts/custom.sh').read_text(), 'custom')
            self.assertEqual((self.root / 'db.properties').read_text(), 'DB_PORT=3333')
            self.assertEqual(upgrade['checksums'](self.root), upgrade['checksums'](self.package))
            with patch('os.replace') as replace:
                upgrade['upgrade'](self.root, self.package)
                replace.assert_not_called()

    def property_upgrade(self, settings='env.properties', extra=''):
        self.package_files(self.package, '1.3.0')
        self.update_file(self.package, 'scripts/upgrade.py', '# patched\n')
        self.update_file(self.package, 'env.properties.example',
                         'GRID_INITIAL_ROWS=500\nCACHE_ENABLED=true\nCACHE_DATA_TTL=60\n' + extra)
        self.update_file(self.package, 'db.properties.example', (ROOT / 'db.properties.example').read_text())
        env, db = self.root / settings, self.root / 'db.properties'
        env.write_bytes(b'# CACHE_ENABLED=false\r\nexport GRID_INITIAL_ROWS=123\r\nLOCAL_KEY=private-value')
        db.write_text(credentials.full_properties('postgres').replace('DB_PORT=5432', 'DB_PORT=5544'))
        return env, db

    def test_upgrade_appends_missing_properties_once_after_preflight(self):
        env, db = self.property_upgrade('.env')
        original = env.read_bytes()
        before = {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()}
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: True, podman=self.fail), patch('builtins.print') as output:
            upgrade['upgrade'](self.root, self.package, check=True)
            self.assertIn('추가 예정', str(output.call_args_list))
            self.assertIn('CACHE_ENABLED', str(output.call_args_list))
            self.assertEqual(before, {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()})
            upgrade['upgrade'](self.root, self.package)
            merged = env.read_bytes()
            self.assertTrue(merged.startswith(original))
            self.assertEqual(merged.count(b'GRID_INITIAL_ROWS='), 1)
            for line in (b'CACHE_ENABLED=true', b'CACHE_DATA_TTL=60'):
                self.assertEqual(merged.splitlines().count(line), 1)
            self.assertFalse((self.root / 'env.properties').exists())
            self.assertEqual(db.read_bytes(), before[db])
            upgrade['upgrade'](self.root, self.package)
            self.assertEqual(env.read_bytes(), merged)
            self.assertNotIn('private-value', str(output.call_args_list))

    def test_required_property_stops_upgrade_without_printing_values(self):
        env, _ = self.property_upgrade(extra='REQUIRED_SETTING=\n')
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: True, podman=self.fail), patch('builtins.print') as output:
            content = env.read_bytes()
            for check, suffix in ((True, b''), (False, b'\r\nREQUIRED_SETTING=\r\n')):
                original = content + suffix
                env.write_bytes(original)
                with self.assertRaises(ValueError) as error:
                    upgrade['upgrade'](self.root, self.package, check=check)
                message = str(error.exception)
                self.assertIn('REQUIRED_SETTING', message)
                self.assertIn('env.properties', message)
                self.assertIn('입력', message)
                self.assertNotIn('private-value', message + str(output.call_args_list))
                self.assertEqual(env.read_bytes(), original)
                self.assertFalse((self.root / '.was-upgrade').exists())

    def test_full_recovers_missing_files_from_public_settings_only(self):
        env, db = self.property_upgrade()
        env.unlink()
        db.unlink()
        self.update_file(self.package, 'env.properties.example',
                         (ROOT / 'deploy/application/env.properties.example').read_text())
        self.app['HostConfig'] = {'PortBindings': {'8080/tcp': [{'HostPort': '9100', 'HostIp': '127.0.0.1'}]}}
        self.app['Config']['Env'] = ['DB_URL=jdbc:postgresql://postgres:5544/applcontainer?sslmode=prefer',
                                     'GRID_LIMIT=20000', 'CACHE_ENABLED=false', 'DB_POOL_SIZE=12',
                                     'APP_PASSWORD=private-value']
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: True, podman=self.fail), patch('builtins.print') as output:
            upgrade['upgrade'](self.root, self.package, check=True)
            self.assertFalse(env.exists() or db.exists())
            upgrade['upgrade'](self.root, self.package)
            for value in ('APP_PORT=9100', 'APP_BIND=127.0.0.1', 'GRID_LIMIT=20000', 'CACHE_ENABLED=false',
                          'GRID_INITIAL_ROWS=500', 'CACHE_MAX_SIZE_MB=256'):
                self.assertIn(value, env.read_text().splitlines())
            with patch.object(credentials, 'ROOT', self.root):
                self.assertEqual(credentials.check_full_properties('postgres'), '5544')
            self.assertIn('DB_POOL_SIZE=12', db.read_text().splitlines())
            self.assertNotIn('private-value', env.read_text() + db.read_text() + str(output.call_args_list))
            for path in (env, db):
                self.assertEqual(path.stat().st_mode & 0o777, 0o600)
                self.assertNotIn(path.name, upgrade['checksums'](self.root))
            # With identical tools and images, only the missing setting should be restored.
            env.write_text(env.read_text().replace('CACHE_DATA_TTL=60\n', ''))
            upgrade['upgrade'](self.root, self.package)
            self.assertEqual(env.read_text().splitlines().count('CACHE_DATA_TTL=60'), 1)

    def test_application_requires_external_settings_and_preserves_vault(self):
        env, db = self.property_upgrade()
        (self.root / 'deployment-target').write_text('application\n')
        (self.root / '.vault/ready').write_text('application\n')
        vault = self.root / '.vault/application/secrets.cms'
        vault.parent.mkdir()
        vault.write_bytes(b'encrypted')
        db.unlink()
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: True, podman=self.fail), patch('builtins.print'):
            with self.assertRaisesRegex(ValueError, 'db.properties'):
                upgrade['upgrade'](self.root, self.package)
            self.assertFalse(db.exists())
            db.write_text('DB_HOST=@vault\nDB_NAME=\nDB_SSL_ENABLED=false\n')
            with self.assertRaisesRegex(ValueError, 'DB_NAME'):
                upgrade['upgrade'](self.root, self.package)
            self.assertNotIn('CACHE_DATA_TTL', env.read_text())
            db.write_text('DB_HOST=@vault\nDB_NAME=@vault\nDB_SSL_ENABLED=false\n')
            upgrade['upgrade'](self.root, self.package)
            self.assertIn('DB_SSL_ENABLED=false', db.read_text().splitlines())
            for key in credentials.RUNTIME_FIELDS:
                self.assertIn(key + '=@vault', db.read_text().splitlines())
            self.assertEqual(vault.read_bytes(), b'encrypted')

    def test_completed_release_repairs_settings_after_legacy_upgrade(self):
        env, db = self.property_upgrade()
        db.write_text(db.read_text().replace('DB_CONNECTION_TIMEOUT_MS=10000\n', ''))
        compose = self.root / 'compose.yaml'
        compose.write_text(compose.read_text() + '      GRID_LIMIT: ${GRID_LIMIT:-3000}\n')
        self.update_file(self.root, 'env.properties.example', 'GRID_INITIAL_ROWS=500\n')
        installed_tool = (self.root / 'scripts/upgrade.py').read_bytes()
        completed = self.root / 'upgrade/completed'
        tar, checksum = self.download(completed)
        (self.root / 'applcontainer-1.2.0-linux-arm64.tar').touch()
        pair = upgrade['directories'](self.root, self.root / 'scripts', None)
        self.assertEqual(pair, (self.root, tar))
        before = {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()}
        apply = upgrade['apply_package']
        with patch.dict(apply.__globals__, active_was=lambda *_: self.app, healthy=lambda _: True,
                        podman=self.fail), patch('builtins.print') as output:
            apply(*pair, check=True)
            self.assertEqual(before, {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()})
            apply(*pair)
            self.assertIn('GRID_INITIAL_ROWS=123', env.read_text())
            self.assertIn('CACHE_ENABLED=true', env.read_text().splitlines())
            self.assertIn('DB_CONNECTION_TIMEOUT_MS=10000', db.read_text().splitlines())
            self.assertIn('DB_PORT=5544', db.read_text().splitlines())
            self.assertIn(credentials.WAS_ENTRIES['CACHE_ENABLED'], compose.read_text())
            self.assertEqual((self.root / 'scripts/upgrade.py').read_bytes(), installed_tool)
            for path in (tar, checksum):
                self.assertEqual(path.read_bytes(), before[path])
            self.assertNotIn('private-value', str(output.call_args_list))
            with patch('os.replace') as replace:
                apply(*pair)
                replace.assert_not_called()

    def test_same_version_repairs_compose_even_after_manually_adding_properties(self):
        env, db = self.property_upgrade()
        apply = upgrade['upgrade']
        with patch.dict(apply.__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: True, podman=self.fail), patch('builtins.print'):
            apply(self.root, self.package)
            original = env.read_bytes(), db.read_bytes()
            compose = self.root / 'compose.yaml'
            compose.write_text(compose.read_text() + '      GRID_LIMIT: ${GRID_LIMIT:-3000}\n')
            apply(self.root, self.package, check=True)
            self.assertNotIn('CACHE_ENABLED:', compose.read_text())
            apply(self.root, self.package)
            self.assertEqual(compose.read_text().count(credentials.WAS_ENTRIES['CACHE_ENABLED']), 1)
            self.assertEqual((env.read_bytes(), db.read_bytes()), original)

    def test_completed_release_cannot_replace_was_or_bypass_verification(self):
        self.property_upgrade()
        completed = self.root / 'upgrade/completed'
        tar, checksum = self.download(completed)
        apply = upgrade['apply_package']
        with patch.dict(apply.__globals__, active_was=lambda *_: self.app, healthy=lambda _: True,
                        podman=self.fail, stage_files=self.fail), patch('builtins.print'):
            checksum.write_text('0' * 64 + '  ' + tar.name + '\n')
            with self.assertRaisesRegex(ValueError, '체크섬'):
                apply(self.root, tar)
            self.update_file(self.package, 'IMAGES.txt',
                             (self.package / 'IMAGES.txt').read_text().replace(self.old[1], 'a' * 64))
            tar, _ = self.download(completed)
            with self.assertRaisesRegex(ValueError, '이미지 ID'):
                apply(self.root, tar)
            self.package_files(self.package, '1.4.0')
            newer, _ = self.download(completed)
            with self.assertRaisesRegex(ValueError, '버전'):
                apply(self.root, newer)
            pending, _ = self.download(self.root)
            self.assertEqual(upgrade['directories'](self.root, self.root, None), (self.root, pending))

    def test_property_changes_roll_back_on_failed_final_health_check(self):
        _, db = self.property_upgrade()
        db.write_text(db.read_text().replace('DB_POOL_SIZE=8\n', ''))
        before = {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()}
        checks = iter([True, False])
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: next(checks), podman=self.fail), patch('builtins.print'):
            with self.assertRaisesRegex(ValueError, '운영 파일을 복구'):
                upgrade['upgrade'](self.root, self.package)
        self.assertEqual(before, {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()})

    def test_mysql_application_preserves_optional_database_and_vault_references(self):
        _, db = self.property_upgrade()
        (self.root / 'deployment-target').write_text('application\n')
        (self.root / 'deployment-engine').write_text('mysql\n')
        (self.root / '.vault/ready').write_text('application\n')
        original = (self.package / 'db.properties.example').read_text().replace('DB_POOL_SIZE=8\n', '')
        original = original.replace('DB_HOST=\n', 'DB_HOST=@vault\n').replace('users=users', 'users=TEST_USERS')
        for key in credentials.RUNTIME_FIELDS:
            original = original.replace(key + '=' + credentials.LOGINS.get(key, '') + '\n', key + '=@vault\n')
        db.write_text(original)
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: True, podman=self.fail), patch('builtins.print'):
            upgrade['upgrade'](self.root, self.package)
        self.assertTrue(db.read_text().startswith(original))
        self.assertEqual(db.read_text().splitlines().count('DB_POOL_SIZE=8'), 1)

    def test_directory_selection_without_prompt(self):
        (self.package / 'deployment-target').unlink()
        resolve = upgrade['directories']
        pair = self.root, self.package
        self.assertEqual(resolve(self.package, self.root, None), pair)
        self.assertEqual(resolve(self.package, self.package, str(self.root)), pair)
        self.assertEqual(resolve(self.root, self.root, str(self.package)), pair)
        with patch.dict(resolve.__globals__, find_installation=lambda: self.root), patch('builtins.input', self.fail):
            self.assertEqual(resolve(self.package, self.package, None), pair)
        with self.assertRaisesRegex(ValueError, '0개'):
            resolve(self.root, self.root, None)
        incoming = self.root / 'upgrade/applcontainer'
        self.package_files(incoming, '3.0.0')
        (incoming / 'deployment-target').unlink()
        self.assertEqual(resolve(self.root, self.package, None), (self.root, incoming))
        older = self.root / 'applcontainer-2.99.99-linux-arm64.tar'
        older.touch()
        self.assertEqual(resolve(self.root, self.root, None), (self.root, incoming))
        (self.root / 'applcontainer-3.0.0-linux-arm64.tar').touch()
        with self.assertRaisesRegex(ValueError, '2개'):
            resolve(self.root, self.root, None)
        with self.assertRaisesRegex(ValueError, '별도의 빈 폴더'):
            resolve(self.root, self.root, str(self.root))

    def test_latest_release_by_numeric_version_and_installed_cpu(self):
        resolve = upgrade['directories']
        folder = self.root / 'upgrade'
        (folder / 'completed').mkdir(parents=True)
        (folder / 'completed/applcontainer-12.0.0-linux-arm64.tar').touch()
        (folder / 'applcontainer-11.0.0-linux-amd64.tar').touch()
        (self.root / 'applcontainer-11.0.0-rc1-linux-arm64.tar').touch()
        with self.assertRaisesRegex(ValueError, 'arm64'):
            resolve(self.root, self.root, None)
        older = self.root / 'applcontainer-2.9.99-linux-arm64.tar'
        older.touch()
        for index, number in enumerate(('2.10.0', '2.10.9', '2.10.10', '9.0.0', '10.0.0')):
            latest = (self.root if index % 2 else folder) / f'applcontainer-{number}-linux-arm64.tar'
            latest.touch()
            os.utime(latest, (1, 1))
            self.assertEqual(resolve(self.root, self.root, None), (self.root, latest))
        self.assertEqual(resolve(self.root, self.root, str(older)), (self.root, older))
        (self.root / latest.name).touch()
        with self.assertRaisesRegex(ValueError, '10.0.0.*2개'):
            resolve(self.root, self.root, None)

    def test_invalid_newest_download_never_falls_back(self):
        older = self.download(self.root)
        latest = self.root / 'applcontainer-1.10.0-linux-arm64.tar'
        checksum = latest.with_name(latest.name + '.sha256')
        latest.write_bytes(older[0].read_bytes())
        apply = upgrade['apply_package']
        with patch.dict(apply.__globals__, upgrade=self.fail):
            pair = upgrade['directories'](self.root, self.root, None)
            self.assertEqual(pair, (self.root, latest))
            with self.assertRaisesRegex(ValueError, '일반 파일'):
                apply(*pair)
            checksum.write_text('0' * 64 + '  ' + latest.name + '\n')
            with self.assertRaisesRegex(ValueError, '체크섬'):
                apply(*pair)
            checksum.write_text(upgrade['digest'](latest) + '  ' + latest.name + '\n')
            for check in (True, False):
                with self.assertRaisesRegex(ValueError, 'IMAGES.txt'):
                    apply(*pair, check=check)
        self.assertTrue(all(path.exists() for path in (*older, latest, checksum)))
        self.assertFalse((self.root / 'upgrade/completed').exists())

    def test_verified_tar_under_installation_and_unsafe_entries(self):
        path = self.root / 'applcontainer-1.4.0-linux-arm64.tar'
        checksum = path.with_name(path.name + '.sha256')
        self.assertFalse(path.exists())
        for name in ['applcontainer/IMAGES.txt', 'applcontainer/../escape', '/invalid']:
            with tarfile.open(path, 'w') as archive:
                item = tarfile.TarInfo(name)
                item.size = 2
                archive.addfile(item, io.BytesIO(b'ok'))
            self.assertEqual(upgrade['directories'](self.root, self.package, None), (self.root, path))
            with self.assertRaisesRegex(ValueError, '체크섬'), upgrade['unpack'](path):
                self.fail()
            checksum.write_text(upgrade['digest'](path) + '  ' + path.name + '\n')
            if name.endswith('IMAGES.txt'):
                with upgrade['unpack'](path) as folder:
                    self.assertEqual((folder / 'IMAGES.txt').read_bytes(), b'ok')
            else:
                with self.assertRaisesRegex(ValueError, '경로'), upgrade['unpack'](path):
                    self.fail()
            self.assertFalse(list(self.root.glob('.incoming-*')))

    def test_already_installed_verified_download_moves_only_after_health_check(self):
        self.package_files(self.package, '1.3.0')
        for path in (self.root / 'scripts').glob('*.sh'):
            path.chmod(0o755)
        files = self.download(self.root / 'upgrade')
        completed = self.root / 'upgrade/completed'
        apply = upgrade['apply_package']
        with patch.dict(apply.__globals__, active_was=lambda *_: self.app, podman=self.fail,
                        stage_files=self.fail, healthy=lambda _: True), patch('builtins.print'):
            apply(self.root, files[0], check=True)
            with patch.dict(apply.__globals__, healthy=lambda _: False), self.assertRaisesRegex(ValueError, '상태'):
                apply(self.root, files[0])
            self.assertFalse(completed.exists())
            original = {path: path.read_bytes() for path in files}
            apply(self.root, files[0])
            for path, content in original.items():
                self.assertFalse(path.exists())
                self.assertEqual((completed / path.name).read_bytes(), content)
            pair = upgrade['directories'](self.root, self.root, None)
            self.assertEqual(pair, (self.root, completed / files[0].name))
            apply(*pair)
            self.update_file(self.package, upgrade['ARCHIVE'], 'other')
            tar, checksum = self.download(self.root)
            with self.assertRaisesRegex(ValueError, '설치본과 다릅니다'):
                apply(self.root, tar)
            self.assertTrue(tar.exists() and checksum.exists())

    def test_preserve_external_download_unpacked_directory_and_unrelated_files(self):
        external = self.download(self.root.parent)
        (self.package / 'deployment-target').unlink()
        local = self.package.rename(self.root / 'applcontainer')
        apply = upgrade['apply_package']
        with patch.dict(apply.__globals__, upgrade=lambda *_: None):
            apply(self.root, external[0])
            apply(self.root, local)
        self.assertTrue(local.is_dir() and all(p.exists() for p in external))
        self.assertFalse((self.root / 'upgrade').exists())

    def test_archive_collision_links_and_unlink_failure_preserve_both_files(self):
        tar, checksum = self.download(self.root)
        alias = self.root.parent / 'alias.tar'
        alias.symlink_to(tar)
        with self.assertRaisesRegex(ValueError, '심볼릭 링크'):
            upgrade['directories'](self.root, self.root, str(alias))
        completed = self.root / 'upgrade/completed'
        completed.parent.mkdir()
        completed.symlink_to(self.package)
        originals = {p: p.read_bytes() for p in (tar, checksum)}
        apply = upgrade['apply_package']
        unlink = Path.unlink

        def fail_checksum(path, *args, **kwargs):
            if path == checksum:
                raise OSError('unlink failed')
            unlink(path, *args, **kwargs)

        with patch.dict(apply.__globals__, upgrade=lambda *_: None):
            with self.assertRaisesRegex(ValueError, '심볼릭 링크'):
                apply(self.root, tar)
            self.assertFalse((self.package / tar.name).exists())
            completed.unlink()
            completed.mkdir()
            other = completed / checksum.name
            other.write_text('other')
            with self.assertRaisesRegex(ValueError, '보관하지 못했습니다'):
                apply(self.root, tar)
            self.assertEqual(other.read_text(), 'other')
            self.assertFalse((completed / tar.name).exists())
            other.unlink()
            with patch.object(Path, 'unlink', fail_checksum), self.assertRaisesRegex(ValueError, 'unlink failed'):
                apply(self.root, tar)
        self.assertFalse(list(completed.iterdir()))
        self.assertEqual(originals, {p: p.read_bytes() for p in originals})

    def test_archive_does_not_move_a_replaced_input(self):
        tar, checksum = self.download(self.root)
        apply = upgrade['apply_package']
        with patch.dict(apply.__globals__, upgrade=lambda *_: checksum.write_text('changed')):
            with self.assertRaisesRegex(ValueError, '반입 파일이 변경'):
                apply(self.root, tar)
        self.assertTrue(tar.is_file())
        self.assertEqual(checksum.read_text(), 'changed')
        self.assertFalse(list((self.root / 'upgrade/completed').iterdir()))

    def test_find_single_was_or_fail_before_modifying_anything(self):
        find = upgrade['find_installation']
        labels = {'com.docker.compose.project': 'test', 'com.docker.compose.project.working_dir': str(self.root)}
        mounts = {'/opt/appl-scripts': 'scripts', '/run/appl-key.pem': '.keys/application/private.pem',
                  '/run/appl-vault': '.vault/application'}
        app = dict(self.app, ImageName=self.old[0],
                   Config={'Labels': labels}, Mounts=[dict(Destination=k, Source=str(self.root / v))
                                                    for k, v in mounts.items()])
        items = []
        with patch.dict(os.environ, {}, clear=True), patch.dict(
                find.__globals__, inspect=lambda *_: items, podman=lambda *_: 'test'):
            with self.assertRaisesRegex(ValueError, '처음 설치'):
                find()
            items.append(app)
            with self.assertRaisesRegex(ValueError, '신규 설치'):
                find()
            for name in ('db.properties', '.vault/application/secrets.cms', '.keys/application/private.pem'):
                (self.root / name).parent.mkdir(parents=True, exist_ok=True)
                (self.root / name).touch()
            self.assertEqual(find(), self.root)
            items.append(app)
            with self.assertRaisesRegex(ValueError, '여러 개'):
                find()
            items.pop()
            app['Mounts'][0]['Source'] = '/other/scripts'
            with self.assertRaisesRegex(ValueError, '마운트'):
                find()

    def test_preflight_and_mixed_installation_do_not_stop_was(self):
        before = {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()}
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: True, podman=self.fail):
            upgrade['upgrade'](self.root, self.package, check=True)
            self.assertEqual(before, {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()})
            (self.root / 'compose.yaml').write_text((self.package / 'compose.yaml').read_text())
            with self.assertRaisesRegex(ValueError, 'compose.yaml'):
                upgrade['upgrade'](self.root, self.package)

    def test_scripts_only_failure_reverts_files(self):
        self.package_files(self.package, '1.3.0')
        for name in ('scripts/start.sh', 'scripts/full-service.py', 'scripts/upgrade.py'):
            self.update_file(self.package, name, '# patched\n')
        (self.root / 'scripts/full-service.py').unlink()
        before = {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()}
        checks = iter([True, False])
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: next(checks), podman=self.fail), patch('builtins.print'):
            with self.assertRaisesRegex(ValueError, '운영 파일을 복구'):
                upgrade['upgrade'](self.root, self.package)
        self.assertEqual(before, {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()})

    def test_modified_or_invalid_scripts_fail_before_stop(self):
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: True, podman=self.fail), patch('builtins.print'):
            for name, invalid in [('scripts/start.sh', 'if then'), ('scripts/full-service.py', 'if :')]:
                self.package_files(self.package, '1.4.0')
                (self.package / name).write_text(invalid)
                with self.assertRaisesRegex(ValueError, '무결성'):
                    upgrade['upgrade'](self.root, self.package)
                self.update_file(self.package, name, invalid)
                with self.assertRaisesRegex(ValueError, '구문'):
                    upgrade['upgrade'](self.root, self.package)
            self.package_files(self.package, '1.4.0')
            (self.root / 'scripts/start.sh').write_text('# local\n')
            with self.assertRaisesRegex(ValueError, '직접 수정'):
                upgrade['upgrade'](self.root, self.package)
            self.assertFalse((self.root / '.was-upgrade').exists())

    def test_shared_entrypoint_is_not_a_host_tool(self):
        self.update_file(self.package, 'scripts/start-service.sh', 'changed')
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app, podman=self.fail):
            with self.assertRaisesRegex(ValueError, '기동 방식'):
                upgrade['upgrade'](self.root, self.package)

    def test_symlink_in_scripts_rejected(self):
        path = self.package / 'scripts/start.sh'
        other = self.package / 'custom.sh'
        path.rename(other)
        path.symlink_to(other)
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app, podman=self.fail):
            with self.assertRaisesRegex(ValueError, '무결성'):
                upgrade['upgrade'](self.root, self.package)

    def test_rollback_keeps_candidate_if_original_is_unavailable(self):
        with patch.dict(upgrade['rollback'].__globals__, inspect=lambda *_: [], podman=self.fail,
                        restore_files=self.fail):
            with self.assertRaises(ValueError):
                upgrade['rollback'](self.root, self.root / 'stage', 'old', 'was', 'candidate', [])

    def test_was_only_arguments(self):
        create = upgrade['creation_args'](self.app, self.old[0], self.new[0])
        self.assertEqual(create, ['create', '--name=trial_application_1', '--requires=trial_postgres_1',
                                  '-p', '127.0.0.1:9100:8080', self.new[0]])
        self.app['Config']['CreateCommand'].insert(2, '--replace')
        with self.assertRaises(ValueError):
            upgrade['creation_args'](self.app, self.old[0], self.new[0])

    def test_upgrade_adds_missing_im_mount_once(self):
        legacy = (self.root / 'compose.yaml').read_text() + '    - ./.vault/application:/run/appl-vault:ro,z\n'
        (self.root / 'compose.yaml').write_text(legacy)
        stage = self.root / 'stage'
        upgrade['stage_files'](self.root, self.package, stage, upgrade['checksums'](self.root),
                               upgrade['checksums'](self.package), self.old, self.new, [])
        compose = (stage / 'next/compose.yaml').read_text()
        self.assertEqual(compose.count(credentials.IM_MOUNT), 1)
        self.assertEqual(credentials.with_im_mount(compose), compose)
        create = upgrade['creation_args']
        command = create(self.app, self.old[0], self.new[0], self.root, compose)
        path = self.root / credentials.IM_KEY
        self.assertEqual(command[-3:], ['-v', f'{path}:{credentials.IM_TARGET}:ro,z', self.new[0]])
        self.app['Config']['CreateCommand'][-1:-1] = command[-3:-1]
        self.app['Mounts'] = [dict(Destination=credentials.IM_TARGET, Source=str(path), RW=False)]
        self.assertEqual(create(self.app, self.old[0], self.new[0], self.root, compose), command)
        self.app['Mounts'][0]['Source'] = '/different/key'
        with self.assertRaisesRegex(ValueError, 'IM_SETTINGS_KEY'):
            create(self.app, self.old[0], self.new[0], self.root, compose)

    def test_upgrade_adds_uncompressed_limit_to_legacy_was_once(self):
        original = (self.root / 'compose.yaml').read_text() + '      EXCEL_ROW_LIMIT: ${EXCEL_ROW_LIMIT:-10000}\n'
        (self.root / 'compose.yaml').write_text(original)
        stage = self.root / 'stage'
        upgrade['stage_files'](self.root, self.package, stage, upgrade['checksums'](self.root),
                               upgrade['checksums'](self.package), self.old, self.new, [])
        compose = (stage / 'next/compose.yaml').read_text()
        self.assertEqual(compose.count(credentials.EXCEL_LIMIT_ENTRY), 1)
        self.assertEqual((self.root / 'compose.yaml').read_text(), original)
        create = upgrade['creation_args']
        baseline = create(self.app, self.old[0], self.new[0])
        self.assertEqual(create(self.app, self.old[0], self.new[0], self.root, compose), baseline)
        setting = 'EXCEL_UNCOMPRESSED_LIMIT=64MB'
        (self.root / 'env.properties').write_text(setting + '\n')
        command = create(self.app, self.old[0], self.new[0], self.root, compose)
        self.assertEqual(command[-3:], ['-e', setting, self.new[0]])
        self.app['Config']['Env'] = [setting]
        self.app['Config']['CreateCommand'][-1:-1] = ['-e', setting]
        self.assertEqual(create(self.app, self.old[0], self.new[0], self.root, compose), command)

    def test_podman_entrypoint_formats_must_match_the_exact_was_command(self):
        create = upgrade['creation_args']
        expected = create(self.app, self.old[0], self.new[0])
        command = '/bin/sh /opt/appl-scripts/start-service.sh application'
        self.app['Config']['Entrypoint'] = command
        self.assertEqual(create(self.app, self.old[0], self.new[0]), expected)
        for other in (None, '', command + ' extra', [command], command.replace('application', 'mysql'),
                      ['/bin/sh', '-c', command]):
            self.app['Config']['Entrypoint'] = other
            with self.assertRaisesRegex(ValueError, 'Entrypoint'):
                create(self.app, self.old[0], self.new[0])

    def test_wrong_architecture_and_invalid_manifest(self):
        manifest = self.package / 'IMAGES.txt'
        manifest.write_text(manifest.read_text().replace('arm64', 'amd64'))
        with self.assertRaisesRegex(ValueError, '무결성'):
            self.record(self.package)
        sums = self.package / 'SHA256SUMS'
        sums.write_text(sums.read_text().replace(upgrade['checksums'](self.package)['IMAGES.txt'],
                                                  upgrade['digest'](manifest)))
        with self.assertRaisesRegex(ValueError, 'CPU'):
            upgrade['upgrade'](self.root, self.package)

    def test_different_schema_rejected_for_selected_engine(self):
        old = upgrade['checksums'](self.root)
        new = upgrade['checksums'](self.package)
        new['db/migration/mysql/V2.sql'] = '0' * 64
        upgrade['compatible'](self.root, self.package, old, new, 'postgres')
        with self.assertRaisesRegex(ValueError, 'DB 설치 SQL'):
            upgrade['compatible'](self.root, self.package, old, new, 'mysql')

    def test_only_reviewed_registry_grant_can_be_added(self):
        grant = upgrade['REGISTRY_GRANT']
        content = (ROOT / 'src/main/resources' / grant).read_text()
        old = upgrade['checksums'](self.root)

        def compatible():
            return upgrade['compatible'](self.root, self.package, old, upgrade['checksums'](self.package), 'postgres')

        self.update_file(self.package, grant, content + 'SELECT 1;\n')
        with self.assertRaisesRegex(ValueError, 'DB 설치 SQL'):
            compatible()
        self.update_file(self.package, grant, content)
        self.assertEqual(compatible(), [grant])
        self.update_file(self.package, 'db/migration/postgresql/V1.sql', 'changed')
        with self.assertRaisesRegex(ValueError, 'DB 설치 SQL'):
            compatible()
        self.update_file(self.package, 'db/migration/postgresql/V1.sql', 'schema')
        (self.root / grant).write_text('local')
        with self.assertRaisesRegex(ValueError, '기존 DB 설치 파일'):
            compatible()

    def test_damaged_archive_does_not_stop_old_was(self):
        (self.package / upgrade['ARCHIVE']).write_bytes(b'corrupt')
        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app,
                        healthy=lambda _: True), patch('subprocess.run') as command:
            with self.assertRaisesRegex(ValueError, '무결성'):
                upgrade['upgrade'](self.root, self.package)
            command.assert_not_called()

    def test_publish_and_file_failure_rollback(self):
        grant = upgrade['REGISTRY_GRANT']
        self.update_file(self.package, grant, (ROOT / 'src/main/resources' / grant).read_text())
        self.update_file(self.package, 'env.properties.example',
                         (ROOT / 'deploy/application/env.properties.example').read_text())
        self.update_file(self.package, 'db.properties.example', (ROOT / 'db.properties.example').read_text())
        env = self.root / 'env.properties'
        env.write_text('APP_BIND=127.0.0.1\nAPP_PORT=9100\nCACHE_ENABLED=false\n')
        (self.root / 'db.properties').write_text('DB_PORT=5544\n')
        compose = self.root / 'compose.yaml'
        compose.write_text(compose.read_text() + '    - ' + credentials.IM_MOUNT + '\n'
                           + '      GRID_LIMIT: ${GRID_LIMIT:-3000}\n')
        with patch.dict(os.environ, IM_SETTINGS_KEY=''):
            credentials.prepare_im_key(self.root, compose.read_text())
        key = self.root / credentials.IM_KEY
        self.app['Mounts'] = [dict(Destination=credentials.IM_TARGET, Source=str(key), RW=False)]
        self.app['Config']['CreateCommand'][-1:-1] = ['-v', f'{key}:{credentials.IM_TARGET}:ro,z']
        tar, checksum = self.download(self.root)
        self.package_files(self.package, '1.3.9')
        older = self.download(self.root / 'upgrade')
        selected = upgrade['directories'](self.root, self.root, None)
        self.assertEqual(selected, (self.root, tar))
        before = {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()}
        calls = []

        def podman(*args, **kwargs):
            calls.append(args)
            if args[:2] == ('image', 'inspect'):
                return self.new[1] + ' linux/arm64'
            if args[0] == 'create':
                return 'candidate'
            if args[:2] == ('container', 'inspect'):
                return json.dumps([{'Image': self.new[1]} if args[2] == 'candidate' else
                                   {'Name': 'previous', 'State': {'Running': False}}])

        real_replace = os.replace

        def fail_manifest(source, target):
            if source.parent.name == 'next' and source.name == 'IMAGES.txt':
                raise OSError('write failed')
            real_replace(source, target)

        with patch.dict(upgrade['upgrade'].__globals__, active_was=lambda *_: self.app, podman=podman,
                        healthy=lambda _: True, wait_ready=lambda *args, **kwargs: None), \
                patch('subprocess.run') as exists, patch('builtins.print'):
            exists.return_value.returncode = 0
            with patch('os.replace', side_effect=fail_manifest), self.assertRaisesRegex(ValueError, '복구와 상태 확인'):
                upgrade['apply_package'](*selected)
            self.assertIn(('start', 'old'), calls)
            self.assertNotIn(('rm', 'old'), calls)
            self.assertEqual(before, {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()})
            upgrade['apply_package'](*selected)
        for path in older:
            self.assertEqual(path.read_bytes(), before[path])
        for path in (tar, checksum):
            self.assertFalse(path.exists())
            self.assertEqual((self.root / 'upgrade/completed' / path.name).read_bytes(), before[path])
        incoming = self.root / 'applcontainer-1.5.0-linux-arm64.tar'
        incoming.touch()
        self.assertEqual(upgrade['directories'](self.root, self.root, None), (self.root, incoming))
        self.assertEqual(self.record(self.root), self.new)
        self.assertEqual(key.read_bytes(), before[key])
        for value in ('CACHE_ENABLED=false', 'CACHE_DATA_TTL=60', 'GRID_INITIAL_ROWS=500'):
            self.assertEqual(env.read_text().splitlines().count(value), 1)
            for command in (call for call in calls if call[0] == 'create'):
                self.assertEqual(command.count(value), 1)
        self.assertIn('DB_PORT=5544', (self.root / 'db.properties').read_text().splitlines())
        self.assertEqual(compose.read_text().count(credentials.IM_MOUNT), 1)
        self.assertEqual((self.root / grant).read_bytes(), upgrade['REGISTRY_GRANT_SQL'])
        self.assertIn(('rm', 'old'), calls)
        self.assertIn('image: database', (self.root / 'compose.yaml').read_text())
        for name, checksum in upgrade['checksums'](self.root).items():
            self.assertEqual(upgrade['digest'](self.root / name), checksum)
