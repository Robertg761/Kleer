import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
TOOLS = pathlib.Path(os.environ.get('KLEER_TOOLCHAINS', ROOT / '.toolchains'))


class AndroidClangTests(unittest.TestCase):
    def test_intrinsics_and_android_runtime_link_for_each_abi(self):
        """Catch mismatched compiler headers, host runtime leaks, or lost 16 KiB alignment."""
        if not (TOOLS / 'android-sdk/ndk/27.2.12479018/source.properties').is_file():
            self.skipTest('Workspace NDK not provisioned; no implicit downloads')
        if not pathlib.Path('/usr/bin/clang').exists() or not shutil.which('llvm-readelf'):
            self.skipTest('Host Clang/LLVM prerequisites not available')
        compilers = (
            ('x86_64-linux-android28-clang', 'Advanced Micro Devices X86-64'),
            ('aarch64-linux-android28-clang', 'AArch64'),
            ('armv7a-linux-androideabi28-clang', 'ARM'),
        )
        with tempfile.TemporaryDirectory() as tmp:
            for compiler, machine in compilers:
                with self.subTest(compiler=compiler):
                    library = pathlib.Path(tmp) / (compiler + '.so')
                    result = subprocess.run([
                        str(TOOLS / 'bin' / compiler), '-shared', '-fPIC',
                        '-Wl,--no-undefined', str(ROOT / 'scripts/tests/android-toolchain-probe.c'),
                        '-llog', '-o', str(library),
                    ], text=True, capture_output=True)
                    self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                    inspected = subprocess.run(['llvm-readelf', '-h', '-l', '-d', str(library)],
                                               text=True, capture_output=True, check=True).stdout
                    self.assertRegex(inspected, r'Machine:\s+' + machine + r'\s*\n')
                    loads = [line for line in inspected.splitlines() if line.lstrip().startswith('LOAD ')]
                    self.assertTrue(loads, inspected)
                    self.assertTrue(all(line.split()[-1] == '0x4000' for line in loads), inspected)
                    relro = [line.split() for line in inspected.splitlines()
                             if line.lstrip().startswith('GNU_RELRO ')]
                    self.assertTrue(relro, inspected)
                    for segment in relro:
                        end = int(segment[2], 16) + int(segment[5], 16)
                        self.assertEqual(end % 16384, 0, f'RELRO end {end:#x}:\n{inspected}')
                    self.assertIn('Shared library: [libc.so]', inspected)
                    self.assertIn('Shared library: [liblog.so]', inspected)
                    self.assertNotIn('libc.so.6', inspected)


if __name__ == '__main__':
    unittest.main()
