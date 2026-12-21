"""Exercise the join between native workers and the package jobs without GitHub."""
import hashlib
import io
import json
import os
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
ci = runpy.run_path(str(SCRIPTS / "ci-native.py"))


def archive(files):
    data = io.BytesIO()
    with ZipFile(data, "w") as bundle:
        for name, value in files.items():
            bundle.writestr(name, value)
    return data.getvalue()


class NativeJoinTest(unittest.TestCase):
    def test_android(self):
        blobs, artifacts = {}, []
        for i, abi in enumerate(ci["ABIS"] + tuple("ffmpeg-" + a for a in ci["ABIS"])):
            data = archive({lib: abi.removeprefix("ffmpeg-") for lib in ci["files"](abi)})
            blobs[str(i)] = data
            artifacts.append(dict(id=i, name="native-" + abi + "-v1", expired=False,
                                  digest="sha256:" + hashlib.sha256(data).hexdigest()))

        def download(command, stdout, check):
            stdout.write(blobs[command[-1].split("/")[-2]])

        with patch.dict(ci["collect"].__globals__, bundle=lambda abi: "native-" + abi + "-v1"), \
                tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, GITHUB_REPOSITORY="a/b",
                GITHUB_RUN_ID="42"), patch("subprocess.check_output", return_value=json.dumps(
                    dict(artifacts=artifacts))) as lookup, patch("subprocess.run", side_effect=download):
            old = os.getcwd()
            try:
                os.chdir(directory)
                ci["collect"]("android")
                self.assertIn("/runs/42/artifacts", lookup.call_args.args[0][-1])
                for abi in ci["ABIS"]:
                    for lib in ("libstremio_core_kotlin.so", "libffmpegJNI.so"):
                        self.assertEqual((Path("app/build/ci-native") / abi / lib).read_text(), abi)
            finally:
                os.chdir(old)

    def test_failed_worker(self):
        results = [json.dumps({"artifacts": []}),
                   json.dumps({"jobs": [{"name": "native-linux", "conclusion": "failure"}]})]
        with patch("subprocess.check_output", side_effect=results), self.assertRaises(SystemExit):
            ci["wait_for"]("a/b", "42", ["native-linux-v1"])
