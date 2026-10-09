import hashlib
import os
import pathlib
import subprocess
import tempfile
import unittest
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
TOOLS = pathlib.Path(os.environ.get('KLEER_TOOLCHAINS', ROOT / '.toolchains'))
SDK_BUILD_TOOLS = pathlib.Path('android-sdk/build-tools/35.0.0')


class SdkAaptTests(unittest.TestCase):
    def setUp(self):
        if not (TOOLS / 'downloads/build-tools.zip').exists() or not (TOOLS / 'host/usr/bin/qemu-x86_64').exists():
            self.skipTest('Workspace SDK/QEMU not provisioned; no implicit downloads')

    def _aapt(self, base, *arguments):
        try:
            return subprocess.run([str(base / SDK_BUILD_TOOLS / 'aapt'), *arguments],
                                  env={**os.environ, 'KLEER_TOOLCHAINS': str(base)},
                                  text=True, capture_output=True)
        except OSError as error:
            self.fail(f'Absolute SDK aapt invocation failed: {error}')

    def test_absolute_sdk_aapt_executes_on_arm_host(self):
        result = self._aapt(TOOLS, 'version')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('Android Asset Packaging Tool', result.stdout)

    def test_absolute_sdk_aapt_reads_test_apk_package_for_utp(self):
        apk = ROOT / 'core-bridge/build/outputs/apk/androidTest/debug/core-bridge-debug-androidTest.apk'
        if not apk.exists():
            self.skipTest('Core instrumentation APK not built')
        result = self._aapt(TOOLS, 'dump', 'badging', str(apk))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("package: name='app.kleer.core.test'", result.stdout)

    def test_bootstrap_restores_pinned_binary_and_wrapper_on_replay(self):
        with zipfile.ZipFile(TOOLS / 'downloads/build-tools.zip') as archive:
            original = archive.read('android-15/aapt')
        with tempfile.TemporaryDirectory(prefix='kleer sdk ') as tmp:
            base = pathlib.Path(tmp)
            sdk = base / SDK_BUILD_TOOLS
            sdk.mkdir(parents=True)
            (base / 'downloads').mkdir()
            (base / 'downloads/build-tools.zip').symlink_to((TOOLS / 'downloads/build-tools.zip').resolve())
            for name in ('host', 'x86-root'):
                (base / name).symlink_to((TOOLS / name).resolve())
            (sdk / 'lib64').symlink_to((TOOLS / SDK_BUILD_TOOLS / 'lib64').resolve())
            (sdk / 'aapt').write_bytes(b'Untrusted preexisting installation')
            # Run the production installer in a separate interpreter, as bootstrap does.
            command = ['python3', '-c',
                       'import importlib.util, pathlib, sys; '
                       's=importlib.util.spec_from_file_location("bootstrap", sys.argv[1]); '
                       'm=importlib.util.module_from_spec(s); s.loader.exec_module(m); '
                       'm.install_sdk_aapt(pathlib.Path(sys.argv[2]))',
                       str(ROOT / 'scripts/bootstrap-toolchains.py'), str(base)]
            for replay in range(2):
                with self.subTest(replay=replay):
                    installed = subprocess.run(command, text=True, capture_output=True)
                    self.assertEqual(installed.returncode, 0, installed.stdout + installed.stderr)
                    self.assertTrue((sdk / 'aapt').is_symlink())
                    self.assertEqual(hashlib.sha256((sdk / 'aapt.x86_64').read_bytes()).digest(),
                                     hashlib.sha256(original).digest())
                    result = self._aapt(base, 'version')
                    self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                    self.assertIn('Android Asset Packaging Tool', result.stdout)
                    if replay == 0:
                        (sdk / 'aapt.x86_64').write_bytes(b'Untrusted preserved copy')


if __name__ == '__main__':
    unittest.main()
