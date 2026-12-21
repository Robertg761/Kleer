import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import prepared_release as release


class PreparedReleaseTest(unittest.TestCase):
    def setUp(self):
        self.repo = "owner/Kleer"
        self.run_info = dict(head_repository={"full_name": self.repo}, head_sha="abc",
                             head_branch="release-candidate", event="push", conclusion="success", id=1)
        self.expected = release.packages(release.version())
        self.artifacts = [dict(id=i, name=name, expired=False, digest="sha256:123")
                          for i, name in enumerate(self.expected)]
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def lookup(self):
        responses = [json.dumps({"workflow_runs": [self.run_info]}),
                     json.dumps({"artifacts": self.artifacts})]
        with patch.object(subprocess, "check_output", side_effect=responses):
            return release.find_build(self.repo, "abc", set(self.expected))

    def test_native_archives_are_not_release_assets(self):
        self.artifacts.append(dict(name="native-linux", expired=True))
        self.assertEqual(self.lookup(), self.artifacts[:-1])

    def test_same_commit(self):
        self.assertEqual(self.lookup(), self.artifacts)

    def test_untrusted_runs(self):
        for key, value in [("head_sha", "other"), ("head_branch", "main"), ("event", "workflow_dispatch"),
                           ("conclusion", "failure"), ("head_repository", {"full_name": "fork/Kleer"})]:
            with self.subTest(key=key), patch.dict(self.run_info, {key: value}):
                self.assertFalse(self.lookup())

    def test_expired_or_incomplete(self):
        self.artifacts[0]["expired"] = True
        self.assertFalse(self.lookup())
        self.artifacts.pop(0)
        self.assertFalse(self.lookup())

    def restore(self, files, corrupt=False, transient=False):
        contents = io.BytesIO()
        with zipfile.ZipFile(contents, "w") as bundle:
            for name in files:
                bundle.writestr(name, b"package")
        data = contents.getvalue()
        artifact = self.artifacts[0]
        artifact["digest"] = "sha256:" + hashlib.sha256(data).hexdigest()

        def download(command, stdout, check):
            nonlocal transient
            if transient:
                transient = False
                stdout.write(b"partial response")
                raise subprocess.CalledProcessError(1, command)
            stdout.write(data + b"x" if corrupt else data)

        with patch.object(subprocess, "run", side_effect=download):
            release.restore(self.repo, artifact, self.expected["kleer-android"], self.root)

    def test_download_retries_without_reusing_partial_data(self):
        with patch.object(release.time, "sleep") as sleep:
            self.restore(self.expected["kleer-android"], transient=True)
            sleep.assert_called_once_with(2)

    def test_archive_integrity(self):
        files = self.expected["kleer-android"]
        with self.assertRaisesRegex(ValueError, "Digest mismatch"):
            self.restore(files, corrupt=True)
        with self.assertRaisesRegex(ValueError, "Unexpected files"):
            self.restore(files | {"../other"})
        self.restore(files)
        self.assertEqual((self.root / next(iter(files))).read_bytes(), b"package")

    def test_publish_checks_uploaded_files_before_edit(self):
        (self.root / "scripts").symlink_to(SCRIPTS)
        (self.root / "RELEASE_NOTES.md").write_text("Test")
        gh = self.root / "gh"
        gh.write_text("""#!/bin/bash
case "$1 $2" in
  api*assets*) cat sums ;;
  api*) echo 42 ;;
  "release edit") touch published ;;
  "release upload") exit 0 ;;
  *) exit 1 ;;
esac
""")
        gh.chmod(0o755)
        dist = self.root / "dist/prepared"
        dist.mkdir(parents=True)
        sums = []
        for name in set().union(*self.expected.values()):
            (dist / name).write_bytes(b"package")
            sums.append(hashlib.sha256(b"package").hexdigest() + "  " + name + "\n")
        env = dict(os.environ, PATH=f"{self.root}:/usr/bin:/bin", VERSION=release.version(),
                   GITHUB_REPOSITORY=self.repo, GITHUB_SHA="abc", PREPARED="true")
        for lines, ok in [(sums[:-1], False), (["0"*64 + sums[0][64:]] + sums[1:], False), (sums, True)]:
            (self.root / "sums").write_text("".join(lines))
            result = subprocess.run(["bash", "scripts/publish-release.sh"], cwd=self.root, env=env,
                                    capture_output=True, text=True)
            self.assertEqual(result.returncode == 0, ok, result.stderr)
            self.assertEqual((self.root / "published").exists(), ok)


if __name__ == "__main__":
    unittest.main()
