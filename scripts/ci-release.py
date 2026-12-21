"""Coordinate draft uploads while the release workers are running."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time

from native_bundle import ABIS
from prepared_release import packages


def api(path, *args):
    return json.loads(subprocess.check_output(["gh", "api", f"repos/{os.environ['GITHUB_REPOSITORY']}/{path}", *args]))


def tag():
    if os.environ["GITHUB_REF"] == "refs/heads/ci/cold-build":
        return f"kleer-benchmark-{os.environ['GITHUB_RUN_ID']}-{os.environ['GITHUB_RUN_ATTEMPT']}"
    return "v" + os.environ["VERSION"]


def digest(path):
    with path.open("rb") as src:
        return "sha256:" + hashlib.file_digest(src, "sha256").hexdigest()


def upload(platform):
    names = packages(os.environ["VERSION"])[platform]
    paths = [Path("dist/release") / name for name in sorted(names)]
    with ThreadPoolExecutor(max_workers=2) as pool:
        expected = {p.name: pool.submit(digest, p) for p in paths}
        subprocess.run(["gh", "release", "upload", tag(), *paths, "--clobber"], check=True)
        for _ in range(8):
            draft = next((r for r in api("releases?per_page=50") if r["tag_name"] == tag() and r["draft"]), None)
            if draft:
                actual = {a["name"]: a["digest"] for a in draft["assets"] if a.get("digest")}
                if names <= actual.keys():
                    if any(actual[n] != expected[n].result() for n in names):
                        raise SystemExit("Uploaded release asset digest mismatch")
                    print("Verified draft assets", *sorted(names))
                    return
            time.sleep(2)
    raise SystemExit("Missing draft asset digest")


def wait_for_workers():
    required = {"android", "lint", "desktop-windows", "desktop-linux", "native-linux", "native-windows"}
    required.update("native-" + prefix + abi for prefix in ("", "ffmpeg-") for abi in ABIS)
    deadline = time.monotonic() + 3600
    while time.monotonic() < deadline:
        jobs = api(f"actions/runs/{os.environ['GITHUB_RUN_ID']}/jobs?per_page=100")["jobs"]
        results = {j["name"].split(" / ")[-1]: j["conclusion"] for j in jobs}
        failures = {k: results[k] for k in required if results.get(k) not in (None, "success")}
        # Let other workers finish their own checks before the rehearsal draft is removed.
        if failures and not any(results[k] is None for k in required & results.keys()):
            raise SystemExit(f"Failed workers: {failures}")
        remaining = sorted(k for k in required if results.get(k) != "success")
        if not remaining:
            return
        print("Waiting for", *remaining, flush=True)
        time.sleep(4 if len(remaining) <= 3 else 12)
    raise SystemExit("Timed out waiting for package checks")


def coordinate():
    cold = os.environ["GITHUB_REF"] == "refs/heads/ci/cold-build"
    draft_id = None
    if cold:
        draft = api("releases", "-X", "POST", "-f", f"tag_name={tag()}", "-F", "draft=true",
                    "-f", "target_commitish=" + os.environ["GITHUB_SHA"], "-f", "name=" + tag())
        draft_id = draft["id"]
    elif not (os.environ["GITHUB_REF"] == "refs/heads/main" or os.environ["GITHUB_REF"].startswith("refs/tags/v")):
        raise SystemExit("Unexpected publication ref")
    try:
        wait_for_workers()
        subprocess.run(["bash", "scripts/publish-release.sh"], check=True,
                       env=dict(os.environ, RELEASE_TAG=tag(), REHEARSE=str(cold).lower()))
    finally:
        if draft_id:
            path = f"releases/{draft_id}"
            check = api(path)
            if check["draft"] and check["tag_name"] == tag() and check["target_commitish"] == os.environ["GITHUB_SHA"]:
                subprocess.run(["gh", "api", "-X", "DELETE", f"repos/{os.environ['GITHUB_REPOSITORY']}/{path}"],
                               check=True)
            else:
                raise SystemExit("Benchmark draft changed unexpectedly, leaving it untouched")


if __name__ == "__main__":
    if sys.argv[1] == "coordinate":
        coordinate()
    else:
        upload(sys.argv[1])
