"""Exercise helper process ordering; concurrent builds must not overlap."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

class GradleSerializationTest(unittest.TestCase):
    def test_helper_serializes_gradle_and_forwards_overrides(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            scripts = root / "scripts"
            scripts.mkdir()
            (root / "toolchains").mkdir()
            shutil.copy(Path(__file__).resolve().parents[1] / "android-build.sh", scripts)
            (scripts / "android-env.sh").write_text(f'export KLEER_ROOT="{root}"\nexport KLEER_TOOLCHAINS="{root}/toolchains"\n')
            (root / "gradlew").write_text('#!/bin/bash\nset -e\necho start >> "$KLEER_ROOT/events"\nprintf "%s\\n" "$@" >> "$KLEER_ROOT/arguments"\nsleep 0.3\necho end >> "$KLEER_ROOT/events"\n')
            (root / "gradlew").chmod(0o755)
            command = ["bash", str(scripts / "android-build.sh"), "gradle", "--max-workers=1", "-Dorg.gradle.jvmargs=-Xmx768m", "test"]
            lock = root / "custom gradle.lock"
            env = {**os.environ, "KLEER_GRADLE_LOCK": str(lock)}
            with subprocess.Popen(command, env=env) as first, subprocess.Popen(command, env=env) as second:
                self.assertEqual(0, first.wait(timeout=10))
                self.assertEqual(0, second.wait(timeout=10))
            self.assertTrue(lock.is_file())
            self.assertEqual(["start", "end", "start", "end"], (root / "events").read_text().splitlines())
            self.assertIn("--max-workers=1", (root / "arguments").read_text())
            self.assertIn("-Dorg.gradle.jvmargs=-Xmx768m", (root / "arguments").read_text())

            # A failed build must report Gradle's exit code to the caller.
            (root / "gradlew").write_text("#!/bin/bash\nexit 42\n")
            self.assertEqual(42, subprocess.run(command, env=env, timeout=10).returncode)
