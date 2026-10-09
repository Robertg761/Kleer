import os
import importlib.util
import pathlib
import re
import struct
import subprocess
import tempfile
import time
import unittest
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
TOOLS = pathlib.Path(os.environ.get('KLEER_TOOLCHAINS', ROOT / '.toolchains'))


class GraphicsPathRebuildTests(unittest.TestCase):
    def test_rejects_unpinned_aar_before_replacing_existing_output(self):
        with tempfile.TemporaryDirectory() as tmp:
            original = pathlib.Path(tmp) / 'untrusted.aar'
            original.write_bytes(b'unpinned archive')
            output = pathlib.Path(tmp) / 'output.aar'
            output.write_bytes(b'existing output')
            result = subprocess.run(['python3', str(ROOT / 'scripts/rebuild-graphics-path.py'),
                                     '--input-aar', str(original), '--output-aar', str(output)],
                                    text=True, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('AAR SHA256 mismatch', result.stderr)
            self.assertEqual(output.read_bytes(), b'existing output')

    def test_rejects_modified_pinned_native_source(self):
        import shutil
        spec = importlib.util.spec_from_file_location('graphics_builder', ROOT / 'scripts/rebuild-graphics-path.py')
        builder = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(builder)
        with tempfile.TemporaryDirectory() as tmp:
            copy = pathlib.Path(tmp) / 'vendor'
            shutil.copytree(builder.VENDOR, copy)
            (copy / 'native/Conic.cpp').write_text('modified source')
            builder.VENDOR = copy
            with self.assertRaisesRegex(ValueError, 'Source SHA256 mismatch'):
                builder.verify_sources()

    def test_rebuilt_native_code_retains_published_classes_and_aligned_relro(self):
        cached = list((TOOLS / 'gradle-home/caches/modules-2/files-2.1/androidx.graphics/graphics-path/1.0.1').glob('*/*.aar'))
        if not cached or not (TOOLS / 'bin/aarch64-linux-android28-clang').exists():
            self.skipTest('Pinned AAR/workspace NDK not provisioned; no implicit downloads')
        with tempfile.TemporaryDirectory(prefix='kleer graphics ') as tmp:
            output = pathlib.Path(tmp) / 'graphics-path.aar'
            result = subprocess.run(['python3', str(ROOT / 'scripts/rebuild-graphics-path.py'),
                                     '--input-aar', str(cached[0]), '--output-aar', str(output)],
                                    text=True, capture_output=True)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            second = pathlib.Path(tmp) / 'graphics-path-second.aar'
            time.sleep(2.1)  # ZIP timestamps have two-second resolution.
            result = subprocess.run(['python3', str(ROOT / 'scripts/rebuild-graphics-path.py'),
                                     '--input-aar', str(cached[0]), '--output-aar', str(second)],
                                    text=True, capture_output=True)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertEqual(output.read_bytes(), second.read_bytes(), 'Rebuild must be byte-reproducible')
            with zipfile.ZipFile(cached[0]) as original, zipfile.ZipFile(output) as rebuilt:
                for name in original.namelist():
                    if not name.startswith('jni/'):
                        self.assertEqual(original.read(name), rebuilt.read(name), name)
                libraries = [name for name in rebuilt.namelist() if name.endswith('.so')]
                self.assertEqual(set(libraries), {
                    'jni/arm64-v8a/libandroidx.graphics.path.so',
                    'jni/armeabi-v7a/libandroidx.graphics.path.so',
                    'jni/x86_64/libandroidx.graphics.path.so',
                })
                for name in libraries:
                    data = rebuilt.read(name)
                    elf64 = data[4] == 2
                    offset = struct.unpack_from('<Q' if elf64 else '<I', data, 32 if elf64 else 28)[0]
                    size, count = struct.unpack_from('<HH', data, 54 if elf64 else 42)
                    relro = []
                    for index in range(count):
                        entry = offset + index * size
                        kind = struct.unpack_from('<I', data, entry)[0]
                        if elf64:
                            address, memory, alignment = (struct.unpack_from('<Q', data, entry + n)[0] for n in (16, 40, 48))
                        else:
                            address, memory, alignment = (struct.unpack_from('<I', data, entry + n)[0] for n in (8, 20, 28))
                        if kind == 1:
                            self.assertGreaterEqual(alignment, 16384)
                        elif kind == 0x6474E552:
                            relro.append(address + memory)
                    self.assertTrue(relro, name)
                    self.assertTrue(all(end % 16384 == 0 for end in relro), (name, relro))
                    native = pathlib.Path(tmp) / pathlib.Path(name).parts[1] / 'graphics.so'
                    native.parent.mkdir()
                    native.write_bytes(data)
                    inspected = subprocess.check_output(['llvm-readelf', '-d', '--dyn-syms', '--wide', str(native)], text=True)
                    self.assertRegex(inspected, r'GLOBAL\s+DEFAULT\s+\d+\s+JNI_OnLoad@@LIBANDROIDX.GRAPHICS.PATH')
                    needed = set(re.findall(r'Shared library: \[([^\]]+)\]', inspected))
                    self.assertIn('libc.so', needed)
                    self.assertLessEqual(needed, {'libandroid.so', 'libm.so', 'libdl.so', 'libc.so'})
                self.assertEqual(rebuilt.read('assets/third_party/ANDROIDX_GRAPHICS_PATH_LICENSE.txt'),
                                 (ROOT / 'vendor/androidx-graphics-path/LICENSE.txt').read_bytes())


if __name__ == '__main__':
    unittest.main()
