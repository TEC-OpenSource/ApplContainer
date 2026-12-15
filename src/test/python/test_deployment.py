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

    def test_profiles(self):
        for arch in ('arm64', 'amd64'):
            self.package = self.base / arch
            self.prepare(arch)
            profiles = self.package / 'profiles'
            self.assertEqual({p.name for p in profiles.iterdir()}, {'mysql', 'postgres'})
            for engine in ('mysql', 'postgres'):
                self.assertEqual({p.name for p in (profiles/engine).iterdir()}, {'full', 'application'})
                for role in ('full', 'application'):
                    path = profiles / engine / role
                    compose = yaml.safe_load((path / 'compose.yaml').read_text())
                    services = compose['services']
                    expected = {'application', engine} if role == 'full' else {'application'}
                    self.assertEqual(set(services), expected)
                    self.assertNotIn('ports', services.get(engine, {}))
                    self.assertNotIn('DB_BIND', (path / '.env.example').read_text())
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
                self.assertEqual(result.returncode, 0, result.stderr)
                expected = ['application.oci.tar']
                if role == 'FULL':
                    expected.append(engine + '.oci.tar')
                self.assertEqual((self.package / 'loads').read_text().splitlines(), expected)
                self.assertEqual((self.package / 'deployment-target').read_text().strip(), role.lower())
                original = self.package / 'profiles' / engine / role.lower() / 'compose.yaml'
                self.assertEqual((self.package / 'compose.yaml').read_bytes(), original.read_bytes())
                alternative = 'full' if role == 'Application' else 'application'
                self.assertNotEqual(subprocess.run(command + [alternative], **options).returncode, 0)
                self.assertEqual((self.package / 'loads').read_text().splitlines(), expected)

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
        names = self.package / 'db-names.properties.example'
        for engine in ('postgres', 'mysql'):
            (self.base / engine).mkdir()
            for target in ('dba', 'application', 'native'):
                output = self.base / engine / target
                result = subprocess.run(
                    [sys.executable, '-B', 'scripts/configure-db.py', engine, '--target', target,
                     '--names', str(names), '--output', str(output)],
                    cwd=self.package, capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                if target == 'application':
                    self.assertTrue((output / 'application.properties').is_file())
                else:
                    self.assertTrue(list(output.rglob('*.sql')))
                    self.assertFalse(list(output.rglob('*.sh')))
            self.assertTrue((self.base / engine / 'native/03-check.sql').is_file())

    def test_database_only_marker_is_rejected(self):
        self.prepare()
        (self.package / 'deployment-target').write_text('database\n')
        for command in (['sh', 'scripts/start.sh'], [sys.executable, '-B', 'scripts/credentials.py', 'init']):
            result = subprocess.run(command, cwd=self.package, text=True, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('installation directory', result.stderr)
        self.assertFalse((self.package / '.vault').exists())
