import base64
import importlib.util
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'scripts'))
import credentials


class ImKeyTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / '.vault').mkdir()
        self.key = self.root / credentials.IM_KEY
        self.marker = self.root / credentials.IM_FINGERPRINT
        self.compose = '    - ' + credentials.IM_MOUNT + '\n'
        self.supplied = base64.b64encode(bytes(range(32)))
        env = patch.dict(os.environ, IM_SETTINGS_KEY='')
        env.start()
        self.addCleanup(env.stop)

    def test_generate_once_and_check_without_writes(self):
        credentials.prepare_im_key(self.root, self.compose, check=True)
        self.assertFalse(self.key.parent.exists())
        self.assertFalse(self.marker.exists())
        with patch('secrets.token_bytes', wraps=credentials.secrets.token_bytes) as random:
            credentials.prepare_im_key(self.root, self.compose)
            initial = self.key.read_bytes()
            self.assertEqual(len(base64.b64decode(initial.strip(), validate=True)), 32)
            self.assertEqual(self.key.parent.stat().st_mode & 0o777, 0o700)
            self.assertEqual(self.key.stat().st_mode & 0o777, 0o444)
            self.assertEqual(self.marker.stat().st_mode & 0o777, 0o600)
            os.environ['IM_SETTINGS_KEY'] = self.supplied.decode()
            credentials.prepare_im_key(self.root, self.compose)
            self.assertEqual(self.key.read_bytes(), initial)
            random.assert_called_once_with(32)

    def test_do_not_regenerate_lost_or_changed_key(self):
        credentials.prepare_im_key(self.root, self.compose)
        initial = self.key.read_bytes()
        self.key.unlink()
        for check in (True, False):
            with self.assertRaisesRegex(ValueError, '복원'):
                credentials.prepare_im_key(self.root, self.compose, check)
            self.assertFalse(self.key.exists())
        self.key.write_bytes(self.supplied)
        with self.assertRaisesRegex(ValueError, '변경'):
            credentials.prepare_im_key(self.root, self.compose)
        self.assertEqual(self.key.read_bytes(), self.supplied)
        self.key.write_bytes(initial)
        credentials.prepare_im_key(self.root, self.compose)

    def test_preserve_valid_file_and_reject_bad_input_before_first_start(self):
        self.key.parent.mkdir()
        for invalid in (b'', b'not-a-key', base64.b64encode(bytes(31)), base64.b64encode(bytes(33))):
            self.key.write_bytes(invalid)
            with self.assertRaisesRegex(ValueError, '32바이트'):
                credentials.prepare_im_key(self.root, self.compose)
            self.assertEqual(self.key.read_bytes(), invalid)
            self.assertFalse(self.marker.exists())
        supplied = self.supplied.rstrip(b'=') + b'\r\n'
        self.key.write_bytes(supplied)
        credentials.prepare_im_key(self.root, self.compose)
        self.assertEqual(self.key.read_bytes(), supplied)

    def test_first_start_accepts_supplied_key(self):
        for source in ('environment', 'env.properties'):
            with self.subTest(source=source):
                if source == 'environment':
                    os.environ['IM_SETTINGS_KEY'] = self.supplied.decode()
                else:
                    os.environ.pop('IM_SETTINGS_KEY')
                    (self.root / source).write_bytes(b'IM_SETTINGS_KEY=' + self.supplied + b'\n')
                credentials.prepare_im_key(self.root, self.compose)
                self.assertEqual(self.key.read_bytes().strip(), self.supplied)
                self.key.unlink()
                self.marker.unlink()

    @unittest.skipUnless(importlib.util.find_spec('dotenv'), 'Quoted settings require python-dotenv')
    def test_import_quoted_key_from_installation_being_upgraded(self):
        (self.root / 'env.properties').write_bytes(b'IM_SETTINGS_KEY="' + self.supplied + b'"\n')
        credentials.prepare_im_key(self.root, self.compose)
        self.assertEqual(self.key.read_bytes().strip(), self.supplied)

    def test_custom_secret_configuration_is_not_replaced(self):
        anchor = '    - ./.vault/application:/run/appl-vault:ro,z\n'
        for line in ('    - ./custom/key:/run/secrets/IM_SETTINGS_KEY:ro,Z',
                     '    IM_SETTINGS_KEY: ${IM_SETTINGS_KEY}', '    - IM_SETTINGS_KEY=${IM_SETTINGS_KEY}'):
            compose = anchor + line + '\n'
            self.assertEqual(credentials.with_im_mount(compose), compose)
            credentials.prepare_im_key(self.root, compose)
            self.assertFalse(self.key.exists())
            self.assertFalse(self.marker.exists())

    def test_link_cannot_redirect_key_or_change_other_file_permissions(self):
        self.key.parent.mkdir()
        other = self.root / 'other'
        other.write_bytes(self.supplied)
        other.chmod(0o600)
        for link in (os.symlink, os.link):
            link(other, self.key)
            with self.assertRaises(ValueError):
                credentials.prepare_im_key(self.root, self.compose)
            self.key.unlink()
            self.assertEqual(other.stat().st_mode & 0o777, 0o600)
