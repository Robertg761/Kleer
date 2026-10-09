import os
import pathlib
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]

class BuildHelperTests(unittest.TestCase):
    def test_doctor_reports_missing_tools_without_bootstrapping(self):
        with tempfile.TemporaryDirectory() as empty:
            result = subprocess.run(['bash', str(ROOT/'scripts/android-build.sh'), 'doctor'], env={**os.environ, 'KLEER_TOOLCHAINS': empty}, text=True, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Missing Java', result.stdout + result.stderr)
            self.assertFalse(list(pathlib.Path(empty).iterdir()))

    def test_invalid_abi_is_rejected_before_cargo(self):
        result = subprocess.run(['bash', str(ROOT/'scripts/build-native.sh')], env={**os.environ, 'KLEER_ABIS': 'arm64-v8a,unexpected'}, text=True, capture_output=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Unsupported ABI: unexpected', result.stdout + result.stderr)


class ApkInspectionTests(unittest.TestCase):
    def test_missing_native_libraries_fail(self):
        import zipfile
        with tempfile.TemporaryDirectory() as tmp:
            apk = pathlib.Path(tmp)/'empty.apk'
            with zipfile.ZipFile(apk, 'w') as z:
                z.writestr('AndroidManifest.xml', 'fixture')
            result = subprocess.run(['python3', str(ROOT/'scripts/inspect-apk.py'), str(apk)], text=True, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Missing native ABIs', result.stderr)

    def test_rejects_four_kib_elf_despite_correct_zip_alignment(self):
        self._check_alignment(4096, success=False)

    def test_accepts_sixteen_kib_elf_and_zip_alignment(self):
        self._check_alignment(16384, success=True)

    def test_rejects_wrong_machine_under_arm64_directory(self):
        self._check_alignment(16384, success=False, machine=62)

    def _check_alignment(self, alignment, success, machine=183):
        import struct
        import zipfile
        elf = bytearray(120)
        elf[:6] = b'\x7fELF\x02\x01'
        struct.pack_into('<H', elf, 18, machine)
        struct.pack_into('<Q', elf, 32, 64)
        struct.pack_into('<HH', elf, 54, 56, 1)
        struct.pack_into('<I', elf, 64, 1)
        struct.pack_into('<Q', elf, 112, alignment)
        with tempfile.TemporaryDirectory() as tmp:
            apk = pathlib.Path(tmp)/'fixture.apk'
            info = zipfile.ZipInfo('lib/arm64-v8a/libstremio_core_kotlin.so')
            padding = 16384 - 30 - len(info.filename)
            info.extra = struct.pack('<HH', 0xFFFF, padding - 4) + bytes(padding - 4)
            with zipfile.ZipFile(apk, 'w') as z:
                z.writestr(info, elf)
            result = subprocess.run(['python3', str(ROOT/'scripts/inspect-apk.py'), str(apk), '--abis', 'arm64-v8a'], text=True, capture_output=True)
            if success:
                self.assertEqual(result.returncode, 0, result.stderr)
            else:
                self.assertNotEqual(result.returncode, 0)
                self.assertIn('ELF machine' if machine != 183 else 'ELF LOAD alignment 4096', result.stderr)

if __name__ == '__main__':
    unittest.main()
