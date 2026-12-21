"""Join the concurrent native builds from this Actions run before packaging."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import subprocess
import sys
import time

from native_bundle import ABIS, bundle, files
from prepared_release import restore


def wait_for(repo, run, targets):
    endpoint = f"repos/{repo}/actions/runs/{run}"
    deadline = time.monotonic() + 1800
    while time.monotonic() < deadline:
        artifacts = json.loads(subprocess.check_output(["gh", "api", endpoint + "/artifacts?per_page=100"]))
        available = {a["name"]: a for a in artifacts["artifacts"] if not a["expired"]}
        missing = [name for name in targets if name not in available]
        if not missing:
            return available
        jobs = json.loads(subprocess.check_output(["gh", "api", endpoint + "/jobs?per_page=100"]))
        for job in jobs["jobs"]:
            if any(name.rsplit("-", 1)[0] == job["name"].split(" / ")[-1] for name in missing) and job["conclusion"] in ("failure", "cancelled", "timed_out"):
                raise SystemExit(f"{job['name']} failed")
        print("Waiting for", *missing, flush=True)
        time.sleep(5)
    raise SystemExit("Timed out waiting for native libraries")


def collect(platform):
    repo = os.environ["GITHUB_REPOSITORY"]
    targets = ABIS + tuple("ffmpeg-" + abi for abi in ABIS) if platform == "android" else (platform,)
    names = {target: bundle(target) for target in targets}
    found = wait_for(repo, os.environ["GITHUB_RUN_ID"], names.values())

    def download(target):
        directory = Path("app/build/ci-native") / target.removeprefix("ffmpeg-") if platform == "android" else Path(".core-cache")
        directory.mkdir(parents=True, exist_ok=True)
        restore(repo, found[names[target]], files(target), directory)

    with ThreadPoolExecutor(max_workers=len(targets)) as pool:
        list(pool.map(download, targets))
    if platform == "windows":
        subprocess.run(["java", "scripts/Core.java", ".core-cache/stremio_core_kotlin.dll"], check=True)


if __name__ == "__main__":
    collect(sys.argv[1])
