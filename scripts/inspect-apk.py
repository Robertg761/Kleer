#!/usr/bin/env python3
"""Verify packaged JNI ABIs and ELF/ZIP 16 KiB alignment without executing code.

64-bit RELRO follows https://developer.android.com/guide/practices/page-sizes#check-relro
"""
import argparse
import struct
import sys
import zipfile


def inspect(path, expected):
    with zipfile.ZipFile(path) as apk, open(path, 'rb') as raw:
        libs = [entry for entry in apk.infolist() if entry.filename.startswith('lib/') and entry.filename.endswith('.so')]
        present = {entry.filename.split('/')[1] for entry in libs if entry.filename.endswith('/libstremio_core_kotlin.so')}
        missing = set(expected) - present
        if missing:
            raise ValueError('Missing native ABIs: ' + ', '.join(sorted(missing)))
        for entry in libs:
            data = apk.read(entry)
            if data[:4] != b'\x7fELF' or data[5] != 1:
                raise ValueError(f'{entry.filename}: expected little-endian ELF')
            abi = entry.filename.split('/')[1]
            machine = struct.unpack_from('<H', data, 18)[0]
            expected_machine = {'arm64-v8a': 183, 'armeabi-v7a': 40, 'x86_64': 62}.get(abi)
            if machine != expected_machine:
                raise ValueError(f'{entry.filename}: ELF machine {machine} does not match ABI {abi}')
            bits = data[4]
            if bits != (1 if abi == 'armeabi-v7a' else 2):
                raise ValueError(f'{entry.filename}: ELF class does not match ABI {abi}')
            if bits == 2:
                phoff = struct.unpack_from('<Q', data, 32)[0]
                entsize, count = struct.unpack_from('<HH', data, 54)
                align_offset, align_format = 48, '<Q'
            elif bits == 1:
                phoff = struct.unpack_from('<I', data, 28)[0]
                entsize, count = struct.unpack_from('<HH', data, 42)
                align_offset, align_format = 28, '<I'
            else:
                raise ValueError(f'{entry.filename}: invalid ELF class')
            loads = 0
            for i in range(count):
                offset = phoff + i * entsize
                kind = struct.unpack_from('<I', data, offset)[0]
                if bits == 2:
                    file_offset, virtual_address = struct.unpack_from('<QQ', data, offset + 8)
                    mem_size = struct.unpack_from('<Q', data, offset + 40)[0]
                else:
                    file_offset, virtual_address = struct.unpack_from('<II', data, offset + 4)
                    mem_size = struct.unpack_from('<I', data, offset + 20)[0]
                if kind == 1:
                    loads += 1
                    align = struct.unpack_from(align_format, data, offset + align_offset)[0]
                    if align < 16384:
                        raise ValueError(f'{entry.filename}: ELF LOAD alignment {align} < 16384')
                    if (virtual_address - file_offset) % 16384:
                        raise ValueError(f'{entry.filename}: ELF LOAD offset/address incongruence')
                elif kind == 0x6474e552 and bits == 2 and (virtual_address + mem_size) % 16384:
                    raise ValueError(f'{entry.filename}: ELF RELRO end {virtual_address + mem_size:#x} is not 16 KiB aligned')
            if not loads:
                raise ValueError(f'{entry.filename}: no ELF LOAD segments')
            if entry.compress_type != zipfile.ZIP_STORED:
                raise ValueError(f'{entry.filename}: native library must be stored uncompressed')
            raw.seek(entry.header_offset + 26)
            filename_len, extra_len = struct.unpack('<HH', raw.read(4))
            data_offset = entry.header_offset + 30 + filename_len + extra_len
            if data_offset % 16384:
                raise ValueError(f'{entry.filename}: ZIP data offset {data_offset} is not 16 KiB aligned')
            print(f'{entry.filename}: ELF LOAD/APK ZIP aligned to 16 KiB; 64-bit RELRO ends checked')
        print('Native APK inspection passed: ' + ', '.join(sorted(present)))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk')
    parser.add_argument('--abis', default='arm64-v8a,armeabi-v7a,x86_64')
    args = parser.parse_args()
    try:
        inspect(args.apk, args.abis.split(','))
    except (OSError, ValueError, struct.error, zipfile.BadZipFile) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
