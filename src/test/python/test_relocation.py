import json
import os
import runpy
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch


ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'scripts'))
import credentials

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

    def test_rollback_leaves_unrelated_installation_alone(self):
        self.service['inspect_project'].return_value = ({'application': self.item}, self.root.parent / 'other')
        self.service['stop_containers'] = Mock()
        with self.assertRaisesRegex(ValueError, '복구'):
            relocate['restore_source'](self.service, self.old, self.root, 'custom', 'mysql')
        self.service['stop_containers'].assert_not_called()
