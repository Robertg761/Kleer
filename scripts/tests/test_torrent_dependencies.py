from pathlib import Path
import hashlib
import json
import subprocess
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]


class TorrentDependencyTests(unittest.TestCase):
    def run_fixture(self, change=None):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            artifacts = {}
            jars = []
            for name, abi in [('libtorrent4j', None), ('libtorrent4j-android-arm', 'armeabi-v7a'),
                              ('libtorrent4j-android-arm64', 'arm64-v8a'), ('libtorrent4j-android-x86_64', 'x86_64')]:
                jar = root / f'{name}-2.1.0-39.jar'
                library = f'lib/{abi}/libtorrent4j.so' if abi else None
                with zipfile.ZipFile(jar, 'w') as archive:
                    archive.writestr(library or 'example.class', b'original')
                artifacts[jar.name] = {'sha256': hashlib.sha256(jar.read_bytes()).hexdigest(),
                    'entry': library, 'nativeSha256': hashlib.sha256(b'original').hexdigest() if abi else None}
                jars.append(jar)
            if change == 'missing': jars.pop()
            if change == 'duplicate': jars.append(jars[-1])
            if change == 'changed': jars[-1].write_bytes(b'corrupted artifact')
            if change == 'native': artifacts[jars[-1].name]['nativeSha256'] = '0' * 64
            if change == 'extra':
                extra = root / 'unapproved.jar'; extra.write_bytes(b'other'); jars.append(extra)
            manifest = root / 'manifest.json'
            manifest.write_text(json.dumps({'version': '2.1.0-39', 'artifacts': artifacts}))
            return subprocess.run(['python3', str(ROOT / 'scripts/verify-torrent-dependencies.py'), str(manifest),
                *map(str, jars)], capture_output=True, text=True)

    def test_exact_complete_java_and_native_set_passes(self):
        result = self.run_fixture()
        self.assertEqual(0, result.returncode, result.stderr)

    def test_changed_or_incomplete_dependencies_cannot_package(self):
        for change in ('missing', 'duplicate', 'changed', 'native', 'extra'):
            with self.subTest(change=change):
                result = self.run_fixture(change)
                self.assertNotEqual(0, result.returncode)
                self.assertIn('Torrent dependency verification failed', result.stderr)

    def test_packaged_native_bytes_must_match_the_pinned_artifacts(self):
        for change in (None, 'missing', 'stripped', 'extra'):
            with self.subTest(change=change), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                artifacts = {}
                entries = {}
                for abi in ('armeabi-v7a', 'arm64-v8a', 'x86_64'):
                    name = f'lib/{abi}/libtorrent4j.so'
                    payload = f'verified upstream {abi}'.encode()
                    entries[name] = payload
                    artifacts[abi] = {'entry': name, 'nativeSha256': hashlib.sha256(payload).hexdigest()}
                target = 'lib/arm64-v8a/libtorrent4j.so'
                if change == 'missing': del entries[target]
                if change == 'stripped': entries[target] = b'rewritten after dependency verification'
                if change == 'extra': entries['lib/x86/libtorrent4j.so'] = b'not approved'
                manifest = root / 'manifest.json'
                manifest.write_text(json.dumps({'version': '2.1.0-39', 'artifacts': artifacts}))
                apk = root / 'app.apk'
                with zipfile.ZipFile(apk, 'w') as archive:
                    for name, payload in entries.items(): archive.writestr(name, payload)
                result = subprocess.run(['python3', str(ROOT / 'scripts/verify-torrent-dependencies.py'),
                    str(manifest), '--apk', str(apk)], capture_output=True, text=True)
                if change is None:
                    self.assertEqual(0, result.returncode, result.stderr)
                else:
                    self.assertNotEqual(0, result.returncode)


if __name__ == '__main__': unittest.main()
