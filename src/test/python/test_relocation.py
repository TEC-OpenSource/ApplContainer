import hashlib
import json
import os
import runpy
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, call, patch


ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'scripts'))
import credentials
import upgrade

relocate = runpy.run_path(str(ROOT / 'scripts/relocate.py'))


class RelocationTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.old = Path(tmp.name).resolve() / 'old'
        self.root = Path(tmp.name).resolve() / 'moved'
        self.root.mkdir()
        self.ready = self.root / '.vault/ready'
        self.env = self.root / 'env.properties'
        self.state = self.root / '.install-state.json'
        self.state.write_text(json.dumps(dict(project='custom', target='full', database='mysql',
                                              directory=str(self.old))))
        for name in ('compose.yaml', 'scripts/start.sh', 'scripts/start-service.sh',
                     'scripts/compose.sh', 'scripts/WasDbProbe.java', 'env.properties', 'db.properties'):
            path = self.root / name
            path.parent.mkdir(exist_ok=True)
            path.touch()
        (self.root / 'deployment-target').write_text('full\n')
        (self.root / 'deployment-engine').write_text('mysql\n')
        self.groups = ['application', 'mysql']
        for group in self.groups:
            for name in (f'.keys/{group}/private.pem', f'.keys/{group}/public.pem', f'.vault/{group}/secrets.cms'):
                path = self.root / name
                path.parent.mkdir(exist_ok=True, parents=True)
                path.write_bytes(b'unchanged')
        self.creds = Mock(wraps=credentials)
        self.creds.GROUPS = credentials.GROUPS
        self.creds.LOGINS = credentials.LOGINS
        self.creds.APPLICATION = credentials.APPLICATION
        self.creds.NATIVE_SETTINGS = credentials.NATIVE_SETTINGS
        self.creds.read_vault.side_effect = lambda image, group: (
            dict(credentials.LOGINS, **dict.fromkeys(credentials.APPLICATION, 'test'))
            if group == 'application' else dict.fromkeys(credentials.GROUPS[group], 'test'))
        self.creds.images.return_value = 'image'
        self.creds.check_full_properties.return_value = '3306'
        self.item = dict(Config={'Labels': {'com.docker.compose.project': 'custom',
                                            'com.docker.compose.project.working_dir': str(self.old)}},
                         ImageName='localhost/applcontainer:test', Image='123')
        (self.root / 'IMAGES.txt').write_text('localhost/applcontainer:test 123 linux/amd64\n')
        self.service = dict(inspect_project=Mock(return_value=({'application': self.item}, self.old)),
                            check_volume=Mock(), was_settings=Mock())
        clean = patch.dict(os.environ, {}, clear=True)
        clean.start()
        self.addCleanup(clean.stop)

    def validate(self):
        return relocate['validate'](self.root, self.root, self.service, self.creds)

    def without_state(self, *projects):
        self.state.unlink()
        self.item.update(Id='was', State={'Running': False})
        self.item['Config']['Env'] = ['DB_URL=jdbc:mysql://mysql:3306/']
        projects = projects or ('custom',)
        apps = [{'Config': {'Labels': {'com.docker.compose.project': name}}} for name in projects]
        ids = [f'was{i}' for i in range(len(apps))]
        self.digest = hashlib.sha256(b'unchanged').hexdigest() + '  /run/appl-vault/secrets.cms'

        def podman(*args):
            if args == ('ps', '-aq', '--filter', 'label=com.docker.compose.service=application'):
                return '\n'.join(ids)
            if args == ('container', 'inspect', *ids):
                return json.dumps(apps)
            if args == ('exec', 'was', 'sha256sum', '/run/appl-vault/secrets.cms'):
                return self.digest
            self.fail(f'Unexpected Podman command: {args}')

        self.service.update(podman=Mock(side_effect=podman), changed_settings=Mock(return_value=[]),
                            installation=Mock(return_value=dict(project='custom', target='full',
                                                               database='mysql', directory=str(self.old))),
                            stop_containers=Mock(), remove_containers=Mock())

    def test_discovery_uses_inspect_without_ps_label_template(self):
        self.without_state(None, '', 'invalid/name', 'custom', 'custom')
        self.assertEqual(self.validate()[:2], ('custom', self.old))
        self.service['inspect_project'].assert_called_once_with('custom', 'mysql')
        self.assertEqual(self.service['podman'].call_args_list, [
            call('ps', '-aq', '--filter', 'label=com.docker.compose.service=application'),
            call('container', 'inspect', 'was0', 'was1', 'was2', 'was3', 'was4'),
        ])

    def test_no_was_skips_inspect_and_preserves_missing_state(self):
        self.without_state()
        self.service['podman'] = Mock(return_value='')
        with self.assertRaisesRegex(ValueError, 'WAS를 찾지'):
            self.validate()
        self.service['podman'].assert_called_once_with('ps', '-aq', '--filter',
                                                       'label=com.docker.compose.service=application')
        self.service['inspect_project'].assert_not_called()
        self.assertFalse(self.state.exists())

    def test_no_state_check_is_read_only_and_apply_saves_identity_before_removal(self):
        self.without_state()
        for tool in ('credentials.py', 'full-service.py'):
            (self.root / 'scripts' / tool).touch()
        def before_remove(*args):
            self.assertEqual(json.loads(self.state.read_text()), self.service['installation'].return_value)
            self.assertEqual(self.ready.read_text(), 'application\nmysql\n')
        self.service['remove_containers'].side_effect = before_remove
        action = relocate['relocate']
        start = Mock()
        with patch.dict(sys.modules, credentials=self.creds), patch('runpy.run_path', return_value=self.service), \
                patch.dict(action.__globals__, start=start), patch.object(sys, 'path', sys.path.copy()):
            action(None, self.root, True)
            self.assertFalse(self.state.exists())
            self.assertFalse(self.ready.exists())
            self.service['stop_containers'].assert_not_called()
            start.assert_not_called()
            action(None, self.root, False)
            self.service['remove_containers'].assert_called_once()
            start.assert_called_once_with(self.root, 'custom')

    def test_running_was_requires_matching_vault(self):
        self.without_state()
        self.item['State']['Running'] = True
        with patch.object(self, 'digest', 'wrong'), self.assertRaisesRegex(ValueError, '암호문'):
            self.validate()
        self.assertEqual(self.validate()[:2], ('custom', self.old))
        self.assertFalse(self.state.exists())

    def test_multiple_candidates_require_explicit_project(self):
        self.without_state('custom', 'second')
        def inspect(project, engine):
            item = dict(self.item, Config=dict(self.item['Config'], Labels={
                'com.docker.compose.project': project, 'com.docker.compose.project.working_dir': str(self.old)}))
            return {'application': item}, self.old
        self.service['inspect_project'].side_effect = inspect
        with self.assertRaisesRegex(ValueError, '여러 개'):
            self.validate()
        with patch.dict(os.environ, COMPOSE_PROJECT_NAME='second'):
            self.assertEqual(self.validate()[0], 'second')
        self.assertFalse(self.state.exists())

    def test_no_candidate_or_mismatched_installation_cannot_recover(self):
        self.without_state()
        for key, value in [('changed_settings', ['APP_PORT']),
                           ('inspect_project', ({}, self.root))]:
            with self.subTest(key=key), patch.dict(self.service, {key: Mock(return_value=value)}):
                with self.assertRaisesRegex(ValueError, 'WAS를 찾지'):
                    self.validate()
        with patch.dict(self.item, Image='456'):
            with self.assertRaisesRegex(ValueError, 'WAS를 찾지'):
                self.validate()
        self.service['check_volume'].side_effect = ValueError('different volume')
        with self.assertRaisesRegex(ValueError, 'WAS를 찾지'):
            self.validate()
        self.assertFalse(self.state.exists())
        self.creds.read_vault.assert_not_called()

    def test_invalid_or_linked_record_is_never_replaced(self):
        self.state.write_text('broken')
        with self.assertRaisesRegex(ValueError, 'install-state'):
            self.validate()
        self.state.unlink()
        self.state.symlink_to(self.root / 'missing')
        with self.assertRaisesRegex(ValueError, 'install-state'):
            self.validate()
        self.service['inspect_project'].assert_not_called()

    def test_missing_ready_and_partial_full_do_not_change_files_during_check(self):
        (self.ready.parent / 'reaady').write_text('application\nmysql\n')
        result = self.validate()
        self.assertTrue(result[-1])
        self.assertEqual(result[0], 'custom')
        self.assertFalse(self.ready.exists())
        self.service['check_volume'].assert_called_once()
        self.assertEqual(self.creds.read_vault.call_count, 2)
        self.ready.write_text('application\nmysql\n')
        self.assertFalse(self.validate()[-1])
        self.ready.write_text('mysql\napplication\n')
        self.assertTrue(self.validate()[-1])

    def test_conflicting_ready_or_extra_vault_is_not_overwritten(self):
        self.ready.write_text('application\npostgres\n')
        with self.assertRaisesRegex(ValueError, 'ready'):
            self.validate()
        self.assertEqual(self.ready.read_text(), 'application\npostgres\n')
        (self.ready.parent / 'postgres').mkdir()
        with self.assertRaisesRegex(ValueError, '서비스 구성'):
            self.validate()

    def test_missing_key_unreadable_secrets_and_symlink(self):
        self.creds.read_vault.side_effect = ValueError('test')
        with self.assertRaisesRegex(ValueError, 'private.pem'):
            self.validate()
        key = self.root / '.keys/application/private.pem'
        key.unlink()
        with self.assertRaisesRegex(ValueError, 'private.pem'):
            self.validate()
        key.symlink_to(self.env)
        with self.assertRaisesRegex(ValueError, 'private.pem'):
            self.validate()
        self.assertFalse(self.ready.exists())

    def test_other_project_image_and_volume_are_rejected(self):
        with patch.dict(os.environ, COMPOSE_PROJECT_NAME='other'):
            with self.assertRaisesRegex(ValueError, 'COMPOSE_PROJECT_NAME'):
                self.validate()
        with patch.dict(self.item, Image='456'):
            with self.assertRaisesRegex(ValueError, '이미지'):
                self.validate()
        self.service['check_volume'].side_effect = ValueError('missing volume')
        with self.assertRaisesRegex(ValueError, 'missing volume'):
            self.validate()
        self.creds.read_vault.assert_not_called()

    def test_only_installation_paths_are_changed(self):
        (self.root / 'tls').mkdir()
        shared = self.root.parent / 'old-shared'
        shared.mkdir()
        text = f'APP_PORT=18980\nDB_TLS_DIR={self.old}/tls\nDB_INIT_DIR={shared}\n'
        self.env.write_text(text)
        updated = self.validate()[5]
        self.assertEqual(updated, text.replace(str(self.old) + '/', str(self.root) + '/'))
        self.assertEqual(self.env.read_text(), text)

    def test_copy_requires_empty_separate_destination_and_explicit_source(self):
        check = relocate['check_destination']
        self.old.mkdir()
        with self.assertRaisesRegex(ValueError, '이전 경로'):
            self.validate()
        with self.assertRaisesRegex(ValueError, '덮어쓰지'):
            check(self.old, self.root, self.old)
        with self.assertRaisesRegex(ValueError, '별도의'):
            check(self.old, self.old / 'copy', self.old)
        empty = self.root.parent / 'empty'
        empty.mkdir()
        check(self.old, empty, self.old)

    def test_unpacked_script_uses_its_own_parent_even_from_other_directory(self):
        home = self.root.parent / 'new'
        (home / 'scripts').mkdir(parents=True)
        (home / 'scripts/relocate.sh').touch()
        with patch.object(upgrade, 'find_installation', return_value=self.root) as find:
            self.assertEqual(relocate['locations'](home, self.old, None), (self.root, home, True))
            self.assertEqual(relocate['locations'](self.root, self.root, None), (None, self.root, False))
            find.assert_called_once()

    def test_fresh_destination_keeps_packaged_tools_and_transfers_only_settings(self):
        home = self.root.parent / 'fresh'
        home.mkdir()
        for root in (self.root, home):
            (root / 'SHA256SUMS').write_text('')
        (home / 'scripts').mkdir()
        (home / 'scripts/start.sh').write_text('packaged')
        for name in ('db/tls/ca.pem', 'im-secrets/IM_SETTINGS_KEY', '.vault/im-key.sha256', 'certs/ca.pem', 'custom.sql'):
            file = self.root / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text('fixture')
        self.env.write_text('DB_TLS_DIR=certs\n')
        relocate['transfer'](self.root, home, self.env, None, True)
        self.assertFalse((home / '.keys').exists())
        relocate['transfer'](self.root, home, self.env, None, False)
        for name in ('db/tls/ca.pem', 'im-secrets/IM_SETTINGS_KEY', '.vault/im-key.sha256', 'certs/ca.pem',
                     '.keys/application/private.pem', '.vault/application/secrets.cms', 'env.properties'):
            self.assertEqual((home / name).read_bytes(), (self.root / name).read_bytes())
        self.assertFalse((home / 'custom.sql').exists())
        self.assertEqual((home / 'scripts/start.sh').read_text(), 'packaged')
        with self.assertRaisesRegex(ValueError, '기존 설정'):
            relocate['check_package'](self.root, home)

    def test_transfer_fails_without_partially_installing_or_overwriting(self):
        home = self.root.parent / 'fresh'
        home.mkdir()
        for root in (self.root, home):
            (root / 'SHA256SUMS').write_text('')
        (home / 'db.properties').write_text('local')
        with self.assertRaisesRegex(ValueError, '이미 설정'):
            relocate['transfer'](self.root, home, self.env, None, False)
        self.assertFalse((home / 'deployment-target').exists())
        self.assertFalse((home / 'compose.yaml').exists())
        self.assertEqual((home / 'db.properties').read_text(), 'local')

    def test_transfer_keeps_full_database_image_after_was_only_upgrade(self):
        home = self.root.parent / 'fresh'
        home.mkdir()
        name = 'archives/mysql.oci.tar'
        for directory, version in ((self.root, 'previous'), (home, 'new')):
            (directory / 'archives').mkdir()
            (directory / name).write_text(version)
            (directory / 'IMAGES.txt').write_text(
                'localhost/applcontainer:2.1.1-arm64  hash  linux/arm64\n'
                f'localhost/applcontainer-mysql:{version}  id  linux/arm64\nmysql source: {version}\n')
            (directory / 'SHA256SUMS').write_text(
                ''.join(f'{upgrade.digest(directory / path)}  {path}\n' for path in (name, 'IMAGES.txt')))
        relocate['transfer'](self.root, home, self.env, 'mysql', False)
        for path in (name, 'IMAGES.txt'):
            self.assertEqual((home / path).read_text(), (self.root / path).read_text())
            upgrade.verify(home, upgrade.checksums(home), path)

    def test_rollback_leaves_unrelated_installation_alone(self):
        self.service['inspect_project'].return_value = ({'application': self.item}, self.root.parent / 'other')
        self.service['stop_containers'] = Mock()
        with self.assertRaisesRegex(ValueError, '복구'):
            relocate['restore_source'](self.service, self.old, self.root, 'custom', 'mysql')
        self.service['stop_containers'].assert_not_called()
