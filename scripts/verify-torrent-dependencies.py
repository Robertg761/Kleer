#!/usr/bin/env python3
"""Fail the build if resolved libtorrent4j artifacts differ from the pinned inventory."""
import hashlib
import json
from pathlib import Path
import sys
import zipfile


def verify(manifest_path, jars):
    manifest = json.loads(Path(manifest_path).read_text())
    expected = manifest['artifacts']
    names = [Path(jar).name for jar in jars]
    if len(names) != len(set(names)) or set(names) != set(expected):
        raise ValueError('Expected the complete unique Java and three-ABI artifact set')
    for jar in map(Path, jars):
        record = expected[jar.name]
        if hashlib.sha256(jar.read_bytes()).hexdigest() != record['sha256']:
            raise ValueError(f'{jar.name}: artifact SHA-256 mismatch')
        with zipfile.ZipFile(jar) as archive:
            native_entries = [name for name in archive.namelist() if name.endswith('.so')]
            entry = record['entry']
            if native_entries != ([entry] if entry else []):
                raise ValueError(f'{jar.name}: unexpected native ABI inventory')
            if entry and hashlib.sha256(archive.read(entry)).hexdigest() != record['nativeSha256']:
                raise ValueError(f'{jar.name}: native SHA-256 mismatch')
    print(f"Verified libtorrent4j {manifest['version']}: Java, ARMv7, ARM64, x86_64 and native hashes")


def verify_apk(manifest_path, apk):
    manifest = json.loads(Path(manifest_path).read_text())
    expected = {record['entry']: record['nativeSha256'] for record in manifest['artifacts'].values()
                if record['entry']}
    with zipfile.ZipFile(apk) as archive:
        entries = [name for name in archive.namelist() if name.endswith('/libtorrent4j.so')]
        if len(entries) != len(set(entries)) or set(entries) != set(expected):
            raise ValueError('APK must contain exactly the three pinned libtorrent4j ABIs')
        for name in entries:
            if hashlib.sha256(archive.read(name)).hexdigest() != expected[name]:
                raise ValueError(f'{name}: packaged native SHA-256 mismatch')
    print(f"Verified packaged libtorrent4j {manifest['version']}: all three native artifact hashes")


if __name__ == '__main__':
    try:
        if len(sys.argv) < 3:
            raise ValueError('usage: verify-torrent-dependencies.py MANIFEST JARS...')
        if sys.argv[2] == '--apk':
            if len(sys.argv) != 4:
                raise ValueError('usage: verify-torrent-dependencies.py MANIFEST --apk APK')
            verify_apk(sys.argv[1], sys.argv[3])
        else:
            verify(sys.argv[1], sys.argv[2:])
    except (OSError, ValueError, KeyError, zipfile.BadZipFile) as error:
        print(f'Torrent dependency verification failed: {error}', file=sys.stderr)
        sys.exit(1)
