import os
import pathlib
import subprocess
import tempfile
import time
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
TOOLS = pathlib.Path(os.environ.get('KLEER_TOOLCHAINS', ROOT / '.toolchains'))


class LinkerFreshnessTests(unittest.TestCase):
    def test_wrapper_only_change_relinks_while_unchanged_inputs_stay_cached(self):
        if not (TOOLS / 'cargo/bin/cargo').exists():
            self.skipTest('Workspace Rust not provisioned; no implicit downloads')
        with tempfile.TemporaryDirectory(prefix='kleer linker ') as tmp:
            root = pathlib.Path(tmp)
            package = root / 'vendor/stremio-core-kotlin/stremio-core-kotlin'
            package.mkdir(parents=True)
            (package / 'Cargo.toml').write_text('[package]\nname="linker-input-probe"\nversion="0.1.0"\nedition="2021"\n')
            (package / 'build.rs').symlink_to(ROOT / 'vendor/stremio-core-kotlin/stremio-core-kotlin/build.rs')
            (package / 'src').mkdir()
            (package / 'src/main.rs').write_text('fn main() { println!("linked"); }\n')
            (root / 'scripts').mkdir()
            wrapper = root / 'scripts/android-clang.sh'
            wrapper.write_text('# original linker\n')
            (root / 'scripts/android-env.sh').write_text('# original environment\n')
            env = {**os.environ, 'CARGO_HOME': str(TOOLS / 'cargo'), 'RUSTUP_HOME': str(TOOLS / 'rustup'),
                   'RUSTUP_TOOLCHAIN': '1.85.1', 'CARGO_TARGET_DIR': str(root / 'target'), 'CARGO_BUILD_JOBS': '1'}
            command = [str(TOOLS / 'cargo/bin/cargo'), 'build', '--offline', '--manifest-path', str(package / 'Cargo.toml')]
            def build():
                result = subprocess.run(command, env=env, text=True, capture_output=True)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                return result.stderr
            build()
            binary = root / 'target/debug/linker-input-probe'
            first = binary.stat().st_mtime_ns
            self.assertNotIn('Compiling linker-input-probe', build())
            self.assertEqual(binary.stat().st_mtime_ns, first)
            time.sleep(0.02)
            wrapper.write_text('# changed linker flags\n')
            self.assertIn('Compiling linker-input-probe', build())
            self.assertGreater(binary.stat().st_mtime_ns, first)
            last = binary.stat().st_mtime_ns
            self.assertNotIn('Compiling linker-input-probe', build())
            self.assertEqual(binary.stat().st_mtime_ns, last)


if __name__ == '__main__':
    unittest.main()
