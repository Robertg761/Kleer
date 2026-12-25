import importlib.util
import os
import pathlib
import stat
import subprocess
import tempfile
import unittest
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
TOOLS = pathlib.Path(os.environ.get('KLEER_TOOLCHAINS', ROOT / '.toolchains'))
NDK_BIN = pathlib.Path('android-sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin')


def bootstrap_module():
    spec = importlib.util.spec_from_file_location('bootstrap', ROOT / 'scripts/bootstrap-toolchains.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


# Resolve only the trusted temporary directory (macOS /var is a symlink).
# Links created beneath it must still reach the extractor unchanged.
class ZipExtractionTests(unittest.TestCase):
    def _archive(self, path, entries):
        with zipfile.ZipFile(path, 'w') as archive:
            for name, payload, mode in entries:
                entry = zipfile.ZipInfo(name)
                entry.create_system = 3
                entry.external_attr = mode << 16
                archive.writestr(entry, payload)

    def test_preserves_symlinks_and_modes_on_fresh_extract_and_replay(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp).resolve()
            archive = root / 'tools.zip'
            self._archive(archive, [('bin/tool', b'original', stat.S_IFREG | 0o755),
                                    ('bin/alias', b'tool', stat.S_IFLNK | 0o777)])
            for _ in range(2):
                bootstrap_module().extract_zip(archive, root / 'out')
                self.assertTrue((root / 'out/bin/alias').is_symlink())
                self.assertEqual((root / 'out/bin/alias').read_bytes(), b'original')
                self.assertEqual((root / 'out/bin/tool').stat().st_mode & 0o777, 0o755)

    def test_rejects_member_and_symlink_escapes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp).resolve()
            for name, payload, mode in [('../escape', b'bad', stat.S_IFREG | 0o644),
                                         ('alias', b'../escape', stat.S_IFLNK | 0o777),
                                         ('alias', b'/tmp/escape', stat.S_IFLNK | 0o777)]:
                with self.subTest(name=name, payload=payload):
                    archive = root / 'bad.zip'
                    self._archive(archive, [(name, payload, mode)])
                    with self.assertRaises(ValueError):
                        bootstrap_module().extract_zip(archive, root / 'out')
                    self.assertFalse((root / 'escape').exists())

    def test_rejects_existing_parent_symlink_without_writing_through_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp).resolve()
            (root / 'out').mkdir()
            (root / 'external').mkdir()
            (root / 'out/bin').symlink_to(root / 'external', target_is_directory=True)
            archive = root / 'tools.zip'
            self._archive(archive, [('bin/tool', b'bad', stat.S_IFREG | 0o755)])
            with self.assertRaises(ValueError):
                bootstrap_module().extract_zip(archive, root / 'out')
            self.assertFalse((root / 'external/tool').exists())

    def test_replaces_leaf_symlink_without_mutating_its_target(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp).resolve()
            (root / 'out').mkdir()
            external = root / 'external'
            external.write_bytes(b'keep')
            (root / 'out/tool').symlink_to(external)
            archive = root / 'tools.zip'
            self._archive(archive, [('tool', b'new', stat.S_IFREG | 0o755)])
            bootstrap_module().extract_zip(archive, root / 'out')
            self.assertEqual(external.read_bytes(), b'keep')
            self.assertFalse((root / 'out/tool').is_symlink())
            self.assertEqual((root / 'out/tool').read_bytes(), b'new')

    def test_rejects_root_symlink_and_indirect_symlink_escape(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp).resolve()
            (root / 'external').mkdir()
            (root / 'linked-root').symlink_to(root / 'external', target_is_directory=True)
            archive = root / 'tools.zip'
            self._archive(archive, [('tool', b'bad', stat.S_IFREG | 0o755)])
            with self.assertRaises(ValueError):
                bootstrap_module().extract_zip(archive, root / 'linked-root')
            (root / 'out').mkdir()
            (root / 'out/external').symlink_to(root / 'external', target_is_directory=True)
            self._archive(archive, [('alias', b'external/tool', stat.S_IFLNK | 0o777)])
            with self.assertRaises(ValueError):
                bootstrap_module().extract_zip(archive, root / 'out')
            self.assertFalse(list((root / 'external').iterdir()))

    def test_rejects_symlink_in_destination_root_ancestors(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp).resolve()
            (root / 'external').mkdir()
            (root / 'linked-root').symlink_to(root / 'external', target_is_directory=True)
            archive = root / 'tools.zip'
            self._archive(archive, [('tool', b'bad', stat.S_IFREG | 0o755)])
            with self.assertRaises(ValueError):
                bootstrap_module().extract_zip(archive, root / 'linked-root/nested')
            self.assertFalse(list((root / 'external').iterdir()))


class NdkStripTests(unittest.TestCase):
    def test_installer_preserves_archive_originals_and_replays_without_following_links(self):
        if not (TOOLS / 'downloads/ndk.zip').exists():
            self.skipTest('Workspace NDK archive not provisioned; no implicit downloads')
        member = 'android-ndk-r27c/toolchains/llvm/prebuilt/linux-x86_64/bin/'
        with zipfile.ZipFile(TOOLS / 'downloads/ndk.zip') as archive:
            original = archive.read(member + 'llvm-objcopy')
            mode = archive.getinfo(member + 'llvm-objcopy').external_attr >> 16
            link = archive.read(member + 'llvm-strip').decode()
        with tempfile.TemporaryDirectory(prefix='kleer ndk ') as tmp:
            base = pathlib.Path(tmp).resolve()
            (base / 'downloads').mkdir()
            (base / 'downloads/ndk.zip').symlink_to((TOOLS / 'downloads/ndk.zip').resolve())
            external = base / 'unrelated'
            external.write_bytes(b'keep')
            for replay in range(2):
                with self.subTest(replay=replay):
                    bootstrap_module().install_ndk_strip(base)
                    strip = base / NDK_BIN / 'llvm-strip'
                    objcopy = strip.parent / 'llvm-objcopy'
                    originals = strip.parent / '.kleer-original'
                    self.assertEqual(strip.resolve(), pathlib.Path('/usr/bin/llvm-strip').resolve())
                    self.assertEqual(objcopy.resolve(), pathlib.Path('/usr/bin/llvm-objcopy').resolve())
                    self.assertEqual(os.readlink(originals / 'llvm-strip'), link)
                    self.assertEqual((originals / 'llvm-objcopy').read_bytes(), original)
                    self.assertEqual((originals / 'llvm-objcopy').stat().st_mode & 0o777, mode & 0o777)
                    subprocess.run([str(strip), '--version'], check=True, capture_output=True)
                    subprocess.run([str(objcopy), '--version'], check=True, capture_output=True)
                    self.assertEqual(external.read_bytes(), b'keep')
                    if replay == 0:
                        (originals / 'llvm-objcopy').unlink()
                        (originals / 'llvm-objcopy').symlink_to(external)
                        objcopy.unlink()
                        objcopy.symlink_to(external)

    def test_absolute_ndk_objcopy_extracts_debug_symbols_without_mutating_android_elf(self):
        if not (TOOLS / NDK_BIN / 'llvm-objcopy').exists():
            self.skipTest('Workspace NDK not provisioned; no implicit downloads')
        with tempfile.TemporaryDirectory() as tmp:
            for compiler, machine in (('aarch64-linux-android28-clang', 'AArch64'),
                                      ('armv7a-linux-androideabi28-clang', 'ARM'),
                                      ('x86_64-linux-android28-clang', 'Advanced Micro Devices X86-64')):
                with self.subTest(compiler=compiler):
                    library = pathlib.Path(tmp) / (compiler + '.so')
                    symbols = library.with_suffix('.dbg')
                    subprocess.run([str(TOOLS / 'bin' / compiler), '-g', '-shared', '-fPIC',
                                    str(ROOT / 'scripts/tests/android-toolchain-probe.c'),
                                    '-llog', '-o', str(library)], check=True, capture_output=True)
                    original = library.read_bytes()
                    try:
                        result = subprocess.run([str(TOOLS / NDK_BIN / 'llvm-objcopy'), '--only-keep-debug',
                                                 str(library), str(symbols)], text=True, capture_output=True)
                    except OSError as error:
                        self.fail(f'Absolute NDK objcopy invocation failed: {error}')
                    self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                    self.assertEqual(library.read_bytes(), original)
                    metadata = subprocess.check_output(['llvm-readelf', '-h', '-S', '--symbols', '--wide',
                                                        str(symbols)], text=True)
                    self.assertEqual(next(line.split(':', 1)[1].strip() for line in metadata.splitlines()
                                          if line.strip().startswith('Machine:')), machine)
                    self.assertIn('.debug_info', metadata)
                    self.assertIn('kleer_allocate', metadata)
                    self.assertIn('kleer_divide', metadata)
                    self.assertTrue(any('.text' in line and 'NOBITS' in line for line in metadata.splitlines()))

    def test_absolute_ndk_strip_removes_debug_info_and_preserves_android_elf(self):
        if not (TOOLS / NDK_BIN / 'llvm-strip').exists():
            self.skipTest('Workspace NDK not provisioned; no implicit downloads')
        with tempfile.TemporaryDirectory() as tmp:
            for compiler in ('aarch64-linux-android28-clang', 'armv7a-linux-androideabi28-clang',
                             'x86_64-linux-android28-clang'):
                with self.subTest(compiler=compiler):
                    library = pathlib.Path(tmp) / (compiler + '.so')
                    subprocess.run([str(TOOLS / 'bin' / compiler), '-g', '-shared', '-fPIC',
                                    str(ROOT / 'scripts/tests/android-toolchain-probe.c'),
                                    '-llog', '-o', str(library)], check=True, capture_output=True)
                    before = subprocess.check_output(['llvm-readelf', '-S', '-l', '--dyn-syms', '--wide', str(library)], text=True)
                    self.assertIn('.debug_info', before)
                    try:
                        result = subprocess.run([str(TOOLS / NDK_BIN / 'llvm-strip'), '--strip-unneeded', str(library)],
                                                text=True, capture_output=True)
                    except OSError as error:
                        self.fail(f'Absolute NDK strip invocation failed: {error}')
                    self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                    after = subprocess.check_output(['llvm-readelf', '-S', '-l', '--dyn-syms', '--wide', str(library)], text=True)
                    self.assertNotIn('.debug_info', after)
                    self.assertEqual([line for line in before.splitlines() if line.lstrip().startswith('LOAD ')],
                                     [line for line in after.splitlines() if line.lstrip().startswith('LOAD ')])
                    self.assertIn('kleer_allocate', after)
                    self.assertIn('kleer_divide', after)
                    self.assertTrue(all(line.split()[-1] == '0x4000' for line in after.splitlines()
                                        if line.lstrip().startswith('LOAD ')))


if __name__ == '__main__':
    unittest.main()
