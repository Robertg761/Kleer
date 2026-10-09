#!/usr/bin/env python3
"""Rebuild only pinned AndroidX graphics-path 1.0.1 JNI, retaining its AAR API."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
VENDOR = ROOT / 'vendor/androidx-graphics-path'
ABIS = {
    'arm64-v8a': ('aarch64-linux-android28-clang', 183, 2),
    'armeabi-v7a': ('armv7a-linux-androideabi28-clang', 40, 1),
    'x86_64': ('x86_64-linux-android28-clang', 62, 2),
}


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify_sources():
    manifest = json.loads((VENDOR / 'source-manifest.json').read_text())
    for entry in manifest['files']:
        path = VENDOR / 'native' / entry['path']
        if digest(path) != entry['sha256']:
            raise ValueError(f'Source SHA256 mismatch: {path}')
    if digest(VENDOR / manifest['license']['path']) != manifest['license']['sha256']:
        raise ValueError('Upstream license SHA256 mismatch')
    return manifest


def write_generated(archive, name, data):
    entry = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
    entry.compress_type = zipfile.ZIP_DEFLATED
    entry.external_attr = 0o100644 << 16
    archive.writestr(entry, data)


def verify_library(path, abi):
    data = path.read_bytes()
    _, machine, elf_class = ABIS[abi]
    if data[:4] != b'\x7fELF' or data[4] != elf_class or struct.unpack_from('<H', data, 18)[0] != machine:
        raise ValueError(f'Wrong Android ELF architecture: {path}')
    elf64 = elf_class == 2
    offset = struct.unpack_from('<Q' if elf64 else '<I', data, 32 if elf64 else 28)[0]
    size, count = struct.unpack_from('<HH', data, 54 if elf64 else 42)
    relro = []
    for index in range(count):
        entry = offset + size * index
        kind = struct.unpack_from('<I', data, entry)[0]
        if elf64:
            file_offset, address, memory, alignment = (struct.unpack_from('<Q', data, entry + n)[0] for n in (8, 16, 40, 48))
        else:
            file_offset, address, memory, alignment = (struct.unpack_from('<I', data, entry + n)[0] for n in (4, 8, 20, 28))
        if kind == 1 and (alignment < 16384 or file_offset % 16384 != address % 16384):
            raise ValueError(f'Unaligned Android LOAD segment: {path}')
        if kind == 0x6474E552:
            relro.append(address + memory)
    if not relro or any(end % 16384 for end in relro):
        raise ValueError(f'Unaligned or missing Android RELRO: {path}: {relro}')
    inspected = subprocess.check_output(['llvm-readelf', '-d', '--dyn-syms', '--wide', str(path)], text=True)
    if not re.search(r'GLOBAL\s+DEFAULT\s+\d+\s+JNI_OnLoad@@LIBANDROIDX.GRAPHICS.PATH', inspected):
        raise ValueError(f'Missing versioned JNI export: {path}')
    needed = sorted(set(re.findall(r'Shared library: \[([^\]]+)\]', inspected)))
    if 'libc.so' not in needed or not set(needed) <= {'libandroid.so', 'libm.so', 'libdl.so', 'libc.so'}:
        raise ValueError(f'Unexpected runtime dependencies: {path}: {needed}')
    return {'abi': abi, 'sha256': digest(path), 'relroEnds': [hex(end) for end in relro], 'needed': needed}


def rebuild(input_aar, output_aar):
    manifest = verify_sources()
    if digest(input_aar) != manifest['artifact']['sha256']:
        raise ValueError(f'Original graphics-path 1.0.1 AAR SHA256 mismatch: {input_aar}')
    tools = Path(os.environ.get('KLEER_TOOLCHAINS', ROOT / '.toolchains'))
    sysroot = tools / 'android-sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/sysroot'
    source = VENDOR / 'native'
    output_aar.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='graphics-path-', dir=output_aar.parent) as tmp:
        work = Path(tmp)
        libraries = {}
        evidence = []
        for abi, (compiler, _, _) in ABIS.items():
            library = work / abi / 'libandroidx.graphics.path.so'
            library.parent.mkdir()
            command = [str(tools / 'bin' / compiler), '-std=c++17', '-O2', '-DNDEBUG', '-fPIC',
                       '-fno-exceptions', '-fno-rtti', '-fvisibility=hidden', '-fvisibility-inlines-hidden',
                       '-ffunction-sections', '-fdata-sections', '-nostdinc++',
                       # libc++ wrappers must precede the compiler's C built-in headers.
                       '-I', str(sysroot / 'usr/include/c++/v1'), '-shared',
                       *[str(source / name) for name in ('Conic.cpp', 'PathIterator.cpp', 'pathway.cpp')],
                       '-Wl,--version-script=' + str(source / 'libandroidx.graphics.path.map'),
                       '-Wl,--gc-sections', '-Wl,--no-undefined', '-Wl,-z,relro', '-Wl,-z,now',
                       '-Wl,-soname,libandroidx.graphics.path.so', '-Wl,--as-needed', '-landroid', '-lm',
                       '-o', str(library)]
            subprocess.run(command, check=True)
            evidence.append(verify_library(library, abi))
            libraries[f'jni/{abi}/libandroidx.graphics.path.so'] = library
        pending = work / 'graphics-path.aar'
        with zipfile.ZipFile(input_aar) as original, zipfile.ZipFile(pending, 'w') as rebuilt:
            for entry in original.infolist():
                if not entry.filename.startswith('jni/'):
                    rebuilt.writestr(entry, original.read(entry))
            for name, library in libraries.items():
                write_generated(rebuilt, name, library.read_bytes())
            for name in ('LICENSE.txt', 'NOTICE.txt'):
                write_generated(rebuilt, 'assets/third_party/ANDROIDX_GRAPHICS_PATH_' + name, (VENDOR / name).read_bytes())
        os.replace(pending, output_aar)
    report = {'artifact': manifest['artifact'], 'sourceCommit': manifest['commit'],
              'outputSha256': digest(output_aar), 'libraries': evidence}
    output_aar.with_suffix('.provenance.json').write_text(json.dumps(report, indent=2) + '\n')
    print(json.dumps(report, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input-aar', required=True, type=Path)
    parser.add_argument('--output-aar', required=True, type=Path)
    args = parser.parse_args()
    rebuild(args.input_aar, args.output_aar)


if __name__ == '__main__':
    main()
