import os
from pathlib import Path
import runpy
import sys
import unittest
from unittest.mock import patch

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
ci = runpy.run_path(str(SCRIPTS / "ci-release.py"))
ENV = dict(GITHUB_RUN_ID="123", GITHUB_RUN_ATTEMPT="2", GITHUB_SHA="abc",
           GITHUB_REPOSITORY="a/b", GITHUB_REF="refs/heads/ci/cold-build", VERSION="0.0.1")


@patch.dict(os.environ, ENV)
class ReleaseTest(unittest.TestCase):
    def test_draft_only(self):
        draft = dict(id=9, tag_name="kleer-benchmark-123-2", draft=True, target_commitish="abc")
        with patch.dict(ci["coordinate"].__globals__, api=lambda *args: draft, wait_for_workers=lambda: None), \
                patch("subprocess.run") as command:
            ci["coordinate"]()
            publish, cleanup = command.call_args_list
            self.assertEqual(publish.kwargs["env"]["REHEARSE"], "true")
            self.assertEqual(publish.kwargs["env"]["RELEASE_TAG"], draft["tag_name"])
            self.assertEqual(cleanup.args[0][-2:], ["DELETE", "repos/a/b/releases/9"])

    def test_does_not_delete_changed_draft(self):
        draft = dict(id=9, draft=False)
        with patch.dict(ci["coordinate"].__globals__, api=lambda *args: draft, wait_for_workers=lambda: None), \
                patch("subprocess.run") as command, self.assertRaises(SystemExit):
            try:
                ci["coordinate"]()
            finally:
                self.assertEqual(command.call_count, 1)

    def test_failed_lint_blocks_publication(self):
        def jobs(_):
            return {"jobs": [dict(name="benchmark / lint", conclusion="failure")]}
        with patch.dict(ci["wait_for_workers"].__globals__, api=jobs), self.assertRaisesRegex(SystemExit, "lint"):
            ci["wait_for_workers"]()

    def test_mismatched_digest(self):
        def draft(_):
            return [dict(tag_name=ci["tag"](), draft=True, assets=[
                dict(name="kleer-android-0.0.1.apk", digest="sha256:wrong")])]
        with patch.dict(ci["upload"].__globals__, api=draft, digest=lambda _: "sha256:right"), \
                patch("subprocess.run"), self.assertRaisesRegex(SystemExit, "digest mismatch"):
            ci["upload"]("kleer-android")
