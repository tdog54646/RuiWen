import importlib.util
import io
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('deploy_hook', Path(__file__).with_name('app.py'))
hook = importlib.util.module_from_spec(spec)
spec.loader.exec_module(hook)


class ReleaseTagTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.app = Path(self.temp.name) / 'app'
        self.app.mkdir()
        self.env = self.app / '.env.docker'
        self.original = 'IMAGE_TAG=bootstrap\nDB_PASSWORD="secret with spaces"\nCOMPOSE_PROFILES=\n'
        self.env.write_text(self.original)
        self.env.chmod(0o600)
        self.up_tags = []

    def archive(self, tag):
        path = Path(self.temp.name) / (tag + '.tgz')
        with tarfile.open(path, 'w:gz') as archive:
            payload = b'test docker image archive'
            info = tarfile.TarInfo(f'ruiwen-{tag}/ruiwen-images-{tag}.tar')
            info.size = len(payload)
            archive.addfile(info, io.BytesIO(payload))
        return path

    def deploy(self, tag, fail=False):
        def fake_run(cmd, *, cwd, log_file, extra_env=None):
            if cmd[0] == 'tar':
                subprocess.run(cmd, cwd=cwd, check=True)
            elif 'up' in cmd:
                env = self.env.read_text()
                self.assertEqual(tag, extra_env['IMAGE_TAG'])
                self.up_tags.append(next(line for line in env.splitlines() if line.startswith('IMAGE_TAG=')))
                self.assertIn('DB_PASSWORD="secret with spaces"', env)
                self.assertIn('legacy-backend', cmd)
                if fail:
                    raise hook.DeployError(hook.HTTPStatus.INTERNAL_SERVER_ERROR, 'fixture compose failure')
        with patch.object(hook, 'APP_DIR', self.app), \
             patch.object(hook, 'RELEASES_DIR', self.app / 'releases'), \
             patch.object(hook, 'run', side_effect=fake_run):
            return hook.deploy_release(self.archive(tag), tag)

    def test_two_releases_run_and_persist_the_uploaded_tag(self):
        self.deploy('release-1')
        self.deploy('release-2')
        self.assertEqual(['IMAGE_TAG=release-1', 'IMAGE_TAG=release-2'], self.up_tags)
        self.assertEqual(self.original.replace('bootstrap', 'release-2'), self.env.read_text())
        self.assertEqual(0o600, self.env.stat().st_mode & 0o777)

    def test_failed_recreation_restores_previous_environment(self):
        with self.assertRaises(hook.DeployError):
            self.deploy('broken', fail=True)
        self.assertEqual(['IMAGE_TAG=broken'], self.up_tags)
        self.assertEqual(self.original, self.env.read_text())



if __name__ == '__main__':
    unittest.main()
