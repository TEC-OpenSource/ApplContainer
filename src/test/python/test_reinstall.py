import runpy
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, call, patch


ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'scripts'))
import upgrade

service = runpy.run_path(str(ROOT / 'scripts/full-service.py'))


class ReinstallTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.origin = self.root / 'previous'
        self.pending = self.root / '.was-replace'
        self.old = self.application('old', self.origin, '1.7.0')
        self.inspect = Mock(return_value=({'application': self.old}, self.origin))
        self.podman = Mock(return_value='')
        context = patch.dict(service['replacement'].__globals__, ROOT=self.root, VAULT=self.root / '.vault',
                             inspect_project=self.inspect, check_version=Mock(return_value='localhost/applcontainer:2.1.1-arm64'),
                             was_settings=Mock(), check_applied=Mock(), podman=self.podman)
        context.start()
        self.addCleanup(context.stop)

    def application(self, cid, root, version):
        mounts = [{'Source': str(root / path), 'Destination': dest, 'Type': 'bind'}
                  for dest, path in service['service_mounts']('application').items()]
        labels = {'com.docker.compose.project': 'trial', 'com.docker.compose.service': 'application',
                  'com.docker.compose.project.working_dir': str(root)}
        return {'Name': 'trial_application_1', 'Id': cid, 'ImageName': f'localhost/applcontainer:{version}-arm64',
                'Config': {'Labels': labels, 'Entrypoint': upgrade.ENTRYPOINT}, 'Mounts': mounts,
                'State': {'Running': True}}

    def test_preflight_pins_id_across_db_check_and_refuses_different_container(self):
        with patch('builtins.print'):
            service['replacement']('trial', preflight=True)
        self.assertEqual(self.pending.read_text(), 'old')
        (self.root / '.vault').mkdir()
        (self.root / '.vault/ready').write_text('application\n')
        self.assertEqual(service['replacement']('trial'), (self.old, self.origin))
        self.old['Id'] = 'different'
        with self.assertRaisesRegex(ValueError, '점검한 WAS'):
            service['replacement']('trial')
        self.podman.assert_not_called()

    def test_podman_44_string_entrypoint_passes_preflight_and_recheck(self):
        self.old['Config']['Entrypoint'] = '/bin/sh /opt/appl-scripts/start-service.sh application'
        with patch('builtins.print'):
            service['replacement']('trial', preflight=True)
        self.assertEqual(service['replacement']('trial'), (self.old, self.origin))
        self.assertEqual(self.pending.read_text(), 'old')
        self.podman.assert_not_called()

    def test_rejected_checks_identify_the_cause_without_exposing_settings(self):
        self.old['Config']['Entrypoint'] = ' '.join(upgrade.ENTRYPOINT) + ' extra-secret'
        self.old['Config']['Env'] = ['DB_URL=jdbc:mysql://private-host/test']
        self.old['Config']['Labels']['com.docker.compose.project'] = 'another'
        with self.assertRaises(ValueError) as error:
            service['replacement']('trial', preflight=True)
        message = str(error.exception)
        for field in ('Entrypoint', 'DB_URL', 'project'):
            self.assertIn(field, message)
        self.assertNotIn('extra-secret', message)
        self.assertNotIn('private-host', message)
        self.assertFalse(self.pending.exists())
        self.podman.assert_not_called()

    def test_installed_or_copied_settings_do_not_trigger_replacement(self):
        for name in ('.install-state.json', '.vault/ready', '.vault/application/secrets.cms',
                     '.keys/application/private.pem'):
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()
            self.assertIsNone(service['replacement']('trial', preflight=True))
            path.unlink()
        self.inspect.assert_not_called()

    def test_external_was_only_and_no_downgrade(self):
        for change in [dict(Name='other_application_1'), dict(Dependencies=['database']),
                       dict(ImageName='localhost/applcontainer:2.2.0-arm64'),
                       dict(Config=dict(self.old['Config'], Env=['DB_URL=jdbc:mysql://mysql/'])),
                       dict(Mounts=self.old['Mounts'] + [dict(Type='volume', Destination='/data')]),
                       dict(Mounts=self.old['Mounts'][:-1])]:
            self.inspect.return_value = ({'application': dict(self.old, **change)}, self.origin)
            with self.assertRaises(ValueError):
                service['replacement']('trial', preflight=True)
        self.assertFalse(self.pending.exists())
        self.podman.assert_not_called()

    def test_name_alone_never_identifies_a_project(self):
        self.inspect.return_value = ({}, self.root)
        self.podman.return_value = 'trial_application_1'
        with self.assertRaisesRegex(ValueError, '프로젝트'):
            service['replacement']('trial', preflight=True)
        self.assertFalse(self.pending.exists())

    def test_remove_only_after_new_was_is_ready(self):
        self.pending.write_text('old')
        new = self.application('new', self.root, '2.1.1')
        new['Config']['Entrypoint'] = ' '.join(upgrade.ENTRYPOINT)
        order = Mock()
        order.attach_mock(self.podman, 'podman')
        with patch.object(upgrade, 'inspect', return_value=[new]), patch.object(upgrade, 'wait_ready', order.ready), \
                patch('subprocess.run') as run, patch('builtins.print'):
            service['replace_application']('trial', self.old, self.origin)
        self.assertIn('--no-deps', run.call_args[0][0])
        self.assertEqual(order.mock_calls[-2:], [call.ready('new'), call.podman('rm', 'old')])
        self.assertFalse(self.pending.exists())

    def test_failed_health_check_preserves_old_container_even_if_folder_deleted(self):
        self.pending.write_text('old')
        new = self.application('new', self.root, '2.1.1')
        stopped = dict(self.old, Name='trial_application_1-previous-old', State={'Running': False})
        with patch.object(upgrade, 'inspect', side_effect=[[new], [stopped]]), patch('subprocess.run'), \
                patch.object(upgrade, 'wait_ready', side_effect=ValueError('readiness')):
            with self.assertRaisesRegex(ValueError, '중지 상태로 보존'):
                service['replace_application']('trial', self.old, self.origin)
        self.assertEqual(self.podman.call_args_list[-3:],
                         [call('stop', 'new'), call('rm', 'new'), call('rename', 'old', 'trial_application_1')])
        self.assertNotIn(call('rm', 'old'), self.podman.call_args_list)
        self.assertEqual(self.pending.read_text(), 'old')

    def test_full_missing_configuration_protects_both_engines_before_init(self):
        for engine in ('postgres', 'mysql'):
            for existing in ('trial_database', 'trial_mysql_database'):
                def exists(command):
                    self.assertEqual(command[:-1], ['podman', 'volume', 'exists'])
                    return Mock(returncode=int(command[-1] != existing))
                with patch('subprocess.run', side_effect=exists), self.assertRaisesRegex(ValueError, existing):
                    service['protect_database']('trial', engine)
        with patch('subprocess.run', return_value=Mock(returncode=125)), self.assertRaisesRegex(ValueError, 'Podman'):
            service['protect_database']('trial', 'mysql')
        self.assertEqual(list(self.root.iterdir()), [])
        self.podman.assert_not_called()
