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
            self.assertIn('Missing native libraries/ABIs', result.stderr)

    def test_rejects_four_kib_elf_despite_correct_zip_alignment(self):
        self._check_alignment(4096, success=False)

    def test_accepts_sixteen_kib_elf_and_zip_alignment(self):
        self._check_alignment(16384, success=True)

    def test_rejects_wrong_machine_under_arm64_directory(self):
        self._check_alignment(16384, success=False, machine=62)

    def test_rejects_unaligned_relro_end_for_both_64_bit_abis(self):
        for abi, machine in [('arm64-v8a', 183), ('x86_64', 62)]:
            with self.subTest(abi=abi):
                self._check_alignment(16384, success=False, machine=machine,
                                      abi=abi, relro_end=0x6000, error='ELF RELRO end')

    def test_accepts_aligned_relro_end(self):
        self._check_alignment(16384, success=True, relro_end=0x8000)

    def test_relro_end_requirement_does_not_apply_to_armv7(self):
        self._check_alignment(16384, success=True, machine=40,
                              abi='armeabi-v7a', relro_end=0x6000)

    def test_rejects_load_offset_address_incongruence(self):
        self._check_alignment(16384, success=False, address=4096,
                              error='ELF LOAD offset/address incongruence')

    def _check_alignment(self, alignment, success, machine=183, abi='arm64-v8a',
                         relro_end=None, address=0, error=None):
        import struct
        import zipfile
        is64 = abi != 'armeabi-v7a'
        header_size, segment_size = (64, 56) if is64 else (52, 32)
        count = 1 + (relro_end is not None)
        elf = bytearray(header_size + segment_size * count)
        elf[:6] = b'\x7fELF' + bytes([2 if is64 else 1, 1])
        struct.pack_into('<H', elf, 18, machine)
        struct.pack_into('<Q' if is64 else '<I', elf, 32 if is64 else 28, header_size)
        struct.pack_into('<HH', elf, 54 if is64 else 42, segment_size, count)
        struct.pack_into('<I', elf, header_size, 1)
        struct.pack_into('<Q' if is64 else '<I', elf, header_size + (16 if is64 else 8), address)
        struct.pack_into('<Q' if is64 else '<I', elf, header_size + (48 if is64 else 28), alignment)
        if relro_end is not None:
            offset = header_size + segment_size
            struct.pack_into('<I', elf, offset, 0x6474e552)
            struct.pack_into('<Q' if is64 else '<I', elf, offset + (16 if is64 else 8), 0x4000)
            struct.pack_into('<Q' if is64 else '<I', elf, offset + (40 if is64 else 20), relro_end - 0x4000)
        with tempfile.TemporaryDirectory() as tmp:
            apk = pathlib.Path(tmp)/'fixture.apk'
            with zipfile.ZipFile(apk, 'w') as z:
                for name in ('libstremio_core_kotlin.so', 'libtorrent4j.so',
                             'libkleer_piececopy.so', 'libffmpegJNI.so'):
                    info = zipfile.ZipInfo(f'lib/{abi}/{name}')
                    base = z.fp.tell() + 30 + len(info.filename.encode())
                    padding = (-base) % 16384
                    if padding < 4:
                        padding += 16384
                    info.extra = struct.pack('<HH', 0xFFFF, padding - 4) + bytes(padding - 4)
                    z.writestr(info, elf)
            result = subprocess.run(['python3', str(ROOT/'scripts/inspect-apk.py'), str(apk), '--abis', abi], text=True, capture_output=True)
            if success:
                self.assertEqual(result.returncode, 0, result.stderr)
            else:
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(error or ('ELF machine' if machine != 183 else 'ELF LOAD alignment 4096'), result.stderr)

class NativeExecutionTests(unittest.TestCase):
    def test_host_jni_invocation_forces_execution_after_native_rebuild(self):
        import shutil
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            scripts = root / 'scripts'
            (scripts / 'tests').mkdir(parents=True)
            shutil.copy(ROOT / 'scripts/test-native-host.sh', scripts)
            shutil.copy(ROOT / 'scripts/host-jni.py', scripts)
            core = root / 'vendor/stremio-core'
            bridge = root / 'vendor/stremio-core-kotlin'
            sources = [core / 'src/player.rs', bridge / 'src/lib.rs', bridge / 'Cargo.lock',
                       core / 'Cargo.toml', bridge / 'proto/model.proto']
            for source in sources:
                source.parent.mkdir(parents=True, exist_ok=True)
                source.write_text('original')
            shutil.copy(ROOT / 'scripts/tests/android-log-stub.c', scripts / 'tests')
            (scripts / 'android-env.sh').write_text("""KLEER_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
KLEER_TOOLCHAINS="$KLEER_ROOT/tools"
CARGO_TARGET_DIR="$KLEER_ROOT/target"
rustc() { printf 'host: aarch64-unknown-linux-gnu\\n'; }
cargo() {
    out="$CARGO_TARGET_DIR/aarch64-unknown-linux-gnu/release"
    mkdir -p "$out"
    echo original > "$out/libstremio_core_kotlin.so"
}
""")
            runner = scripts / 'android-build.sh'
            runner.write_text('#!/usr/bin/env bash\n' + "printf '%s\\n' \"$@\"\n")
            runner.chmod(0o755)
            result = subprocess.run(['bash', '-c', 'uname() { echo Linux; }; source "$0"',
                                     str(scripts / 'test-native-host.sh')], text=True, capture_output=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            arguments = result.stdout.splitlines()
            self.assertIn('--rerun-tasks', arguments)
            self.assertIn(':core-bridge:testDebugUnitTest', arguments)
            self.assertIn('-x', arguments)
            self.assertIn(':core-bridge:buildNative', arguments)
            self.assertIn(':playback:buildTorrentJni', arguments)
            self.assertIn(':playback:buildFfmpegJni', arguments)
            directory = next(arg.split('=', 1)[1] for arg in arguments if arg.startswith('-Pkleer.nativeHostLib='))
            library = pathlib.Path(directory) / 'libstremio_core_kotlin.so'
            verify = ['python3', str(scripts / 'host-jni.py'), 'verify', str(library)]
            (bridge / 'target').mkdir()
            (bridge / 'target/generated.rs').write_text('ignored')
            subprocess.run(verify, check=True)
            for path in [*sources, library, library.with_suffix('.so.sha256')]:
                with self.subTest(path=path):
                    original = path.read_bytes()
                    path.write_bytes(b'changed')
                    result = subprocess.run(verify, text=True, capture_output=True)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn('scripts/test-native-host.sh', result.stderr)
                    path.write_bytes(original)
            library.unlink()
            self.assertNotEqual(subprocess.run(verify, capture_output=True).returncode, 0)

    def _native_environment(self, overrides):
        names = ('CARGO_PROFILE_RELEASE_LTO', 'CARGO_PROFILE_RELEASE_DEBUG', 'CARGO_BUILD_JOBS')
        env = {key: value for key, value in os.environ.items() if key not in names}
        env.update(overrides)
        result = subprocess.run(['bash', '-c', 'source "$1"; printf "%s,%s,%s" "${CARGO_PROFILE_RELEASE_LTO-unset}" "${CARGO_PROFILE_RELEASE_DEBUG-unset}" "${CARGO_BUILD_JOBS-unset}"', '_', str(ROOT / 'scripts/android-env.sh')], env=env, text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout

    def test_native_build_defaults_bound_memory(self):
        self.assertEqual(self._native_environment({}), 'false,0,2')

    def test_native_build_defaults_preserve_explicit_overrides(self):
        self.assertEqual(self._native_environment({'CARGO_PROFILE_RELEASE_LTO': 'true', 'CARGO_PROFILE_RELEASE_DEBUG': '1', 'CARGO_BUILD_JOBS': '4'}), 'true,1,4')


if __name__ == '__main__':
    unittest.main()
