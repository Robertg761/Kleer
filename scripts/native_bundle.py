"""Version native bundles by their exact Git inputs, independently of the app version."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys

from prepared_release import restore

ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")
CORE = "libstremio_core_kotlin.so"
FFMPEG = "libffmpegJNI.so"


def files(target):
    if target in ABIS:
        return {CORE, FFMPEG}
    return {"windows": {"stremio_core_kotlin.dll"}, "linux": {CORE}}[target]


def bundle(target):
    paths = ["vendor/stremio-core", "vendor/stremio-core-kotlin", "scripts/native_bundle.py",
             ".github/workflows/build-packages.yml"]
    if target in ABIS:
        paths += ["scripts/" + name + ".sh" for name in ("build-native", "android-env", "android-clang",
                  "ci-toolchains", "ci-setup-android", "build-ffmpeg")]
        paths.append("vendor/media3-decoder-ffmpeg/jni")
    else:
        paths += ["desktop/native", "desktop/scripts/build-native." + ("ps1" if target == "windows" else "sh")]
    tree = subprocess.check_output(["git", "ls-tree", "-rz", "HEAD", "--", *paths])
    return f"native-{target}-{hashlib.sha256(tree).hexdigest()}"


def trusted(run, repo):
    return (run.get("path") == ".github/workflows/release.yml" and run.get("event") == "push"
            and run.get("head_branch") in ("main", "release-candidate")
            and run.get("conclusion") == "success"
            and (run.get("head_repository") or {}).get("full_name") == repo)


def reuse(target, name):
    repo = os.environ["GITHUB_REPOSITORY"]

    def api(path):
        return json.loads(subprocess.check_output(["gh", "api", f"repos/{repo}/actions/{path}"]))

    try:
        for item in api(f"artifacts?name={name}&per_page=30")["artifacts"]:
            if item["expired"] or item["name"] != name or not item.get("digest"):
                continue
            source = item.get("workflow_run") or {}
            if source.get("head_branch") not in ("main", "release-candidate"):
                continue
            run = api(f"runs/{source['id']}")
            if trusted(run, repo) and run["head_sha"] == source["head_sha"]:
                break
        else:
            return False
    except subprocess.CalledProcessError:
        print("::warning::Native bundle lookup unavailable. Rebuilding from source.")
        return False
    out = Path("native-out")
    out.mkdir()
    restore(repo, item, files(target), out)
    print(f"Verified {name} from run {run['id']}")
    return True


if __name__ == "__main__":
    target = sys.argv[1]
    name = bundle(target)
    found = os.environ["COLD"].lower() != "true" and reuse(target, name)
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print(f"name={name}", file=output)
        print(f"found={str(found).lower()}", file=output)
