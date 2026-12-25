import contextlib
import importlib.util
import io
from pathlib import Path
import struct
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('apk_inspector', ROOT / 'scripts/inspect-apk.py')
inspector = importlib.util.module_from_spec(spec)
spec.loader.exec_module(inspector)


def elf(abi, *, alignment=None, elf_class=None, virtual_address=0, relro_end=None):
    bits, machine = {'arm64-v8a': (2, 183), 'armeabi-v7a': (1, 40), 'x86_64': (2, 62)}[abi]
    bits = elf_class or bits
    alignment = alignment or (4096 if abi == 'armeabi-v7a' else 16384)
    data = bytearray(256)
    data[:7] = b'\x7fELF' + bytes([bits, 1, 1])
    struct.pack_into('<H', data, 18, machine)
    if bits == 2:
        struct.pack_into('<Q', data, 32, 64)
        struct.pack_into('<HH', data, 54, 56, 2 if relro_end else 1)
        struct.pack_into('<IIQQQQQQ', data, 64, 1, 5, 0, virtual_address, 0, 256, 256, alignment)
        if relro_end: struct.pack_into('<IIQQQQQQ', data, 120, 0x6474e552, 4, 0, 0, 0, 256, relro_end, 1)
    else:
        struct.pack_into('<I', data, 28, 52)
        struct.pack_into('<HH', data, 42, 32, 1)
        struct.pack_into('<IIIIIIII', data, 52, 1, 0, virtual_address, 0, 256, 256, 5, alignment)
    return bytes(data)


class TorrentPackagingTests(unittest.TestCase):
    def inspect(self, entries, abis):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'test.apk'
            with zipfile.ZipFile(path, 'w') as archive:
                for name, data in entries.items():
                    item = zipfile.ZipInfo(name)
                    base = archive.fp.tell() + 30 + len(name.encode())
                    padding = (-base) % 16384
                    if padding < 4: padding += 16384
                    item.extra = struct.pack('<HH', 0xcafe, padding - 4) + bytes(padding - 4)
                    archive.writestr(item, data)
            with contextlib.redirect_stdout(io.StringIO()):
                inspector.inspect(path, abis)

    def libraries(self, abi):
        return {f'lib/{abi}/{name}': elf(abi) for name in (
            'libstremio_core_kotlin.so', 'libtorrent4j.so', 'libkleer_piececopy.so', 'libffmpegJNI.so')}

    def test_arm32_4k_load_is_accepted_with_16k_zip_alignment(self):
        self.inspect(self.libraries('armeabi-v7a'), ['armeabi-v7a'])

    def test_each_native_library_is_required(self):
        for missing in self.libraries('arm64-v8a'):
            with self.subTest(missing=missing):
                entries = self.libraries('arm64-v8a')
                del entries[missing]
                with self.assertRaises(ValueError) as error:
                    self.inspect(entries, ['arm64-v8a'])
                self.assertEqual(str(error.exception), f'Missing native libraries/ABIs: {missing}')

    def test_wrong_elf_class_is_rejected_even_if_machine_matches(self):
        entries = self.libraries('x86_64')
        entries['lib/x86_64/libkleer_piececopy.so'] = elf('x86_64', elf_class=1)
        with self.assertRaisesRegex(ValueError, 'class'):
            self.inspect(entries, ['x86_64'])

    def test_64bit_4k_load_is_rejected(self):
        entries = self.libraries('arm64-v8a')
        entries['lib/arm64-v8a/libkleer_piececopy.so'] = elf('arm64-v8a', alignment=4096)
        with self.assertRaisesRegex(ValueError, 'alignment'):
            self.inspect(entries, ['arm64-v8a'])

    def test_64bit_noncongruent_load_is_rejected(self):
        entries = self.libraries('arm64-v8a')
        entries['lib/arm64-v8a/libkleer_piececopy.so'] = elf('arm64-v8a', virtual_address=4096)
        with self.assertRaisesRegex(ValueError, 'congruen'):
            self.inspect(entries, ['arm64-v8a'])

    def test_64bit_partial_relro_page_is_rejected(self):
        entries = self.libraries('x86_64')
        entries['lib/x86_64/libkleer_piececopy.so'] = elf('x86_64', relro_end=4096)
        with self.assertRaisesRegex(ValueError, 'RELRO'):
            self.inspect(entries, ['x86_64'])


if __name__ == '__main__': unittest.main()
