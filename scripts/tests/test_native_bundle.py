"""Exercise native artifact versioning, provenance checks and cold isolation."""
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import native_bundle as native


class BundleTests(unittest.TestCase):
    def test_native_inputs_and_targets_change_name(self):
        with patch.object(subprocess, "check_output", side_effect=[b"tree", b"tree", b"changed"]):
            android = native.bundle("arm64-v8a")
            self.assertNotEqual(android, native.bundle("x86_64"))
            self.assertNotEqual(android, native.bundle("arm64-v8a"))

    def test_cold_does_not_lookup_artifacts(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "output"
            with patch.dict(os.environ, COLD="true", GITHUB_OUTPUT=str(path)), \
                    patch.object(sys, "argv", ["native_bundle.py", "windows"]), \
                    patch.object(subprocess, "check_output", return_value=b"tree") as cmd:
                runpy.run_path(str(SCRIPTS / "native_bundle.py"), run_name="__main__")
            self.assertEqual(cmd.call_count, 1)
            self.assertEqual(cmd.call_args.args[0][0], "git")
            self.assertIn("found=false", path.read_text())

    def test_provenance(self):
        repo = "owner/Kleer"
        run = dict(id=12, head_branch="main", event="push", head_sha="abc",
                   head_repository=dict(full_name=repo), conclusion="success",
                   path=".github/workflows/release.yml")
        item = dict(id=23, expired=False, name="native-linux-v1", digest="sha256:123",
                    workflow_run=dict(id=12, head_branch="main", head_sha="abc"))
        for change in [{}, {"event": "pull_request"}, {"head_branch": "ci/cold-build"},
                       {"head_repository": {"full_name": "fork/Kleer"}}, {"conclusion": "failure"},
                       {"path": ".github/workflows/other.yml"}, {"head_sha": "changed"}]:
            responses = [json.dumps(dict(artifacts=[item])), json.dumps(run | change)]
            with self.subTest(change=change), patch.dict(os.environ, GITHUB_REPOSITORY=repo), \
                    patch.object(subprocess, "check_output", side_effect=responses), \
                    patch.object(Path, "mkdir"), patch.object(native, "restore") as restore:
                self.assertEqual(native.reuse("linux", item["name"]), not change)
                self.assertEqual(restore.called, not change)

    def test_expired_bundle_causes_rebuild(self):
        item = dict(id=5, expired=True, name="native-linux-abc")
        with patch.dict(os.environ, GITHUB_REPOSITORY="owner/Kleer"), \
                patch.object(subprocess, "check_output", return_value=json.dumps(dict(artifacts=[item]))):
            self.assertFalse(native.reuse("linux", item["name"]))
