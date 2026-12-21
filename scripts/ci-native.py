"""Join the concurrent native builds from this Actions run before packaging."""
import json
import os
from pathlib import Path
import subprocess
import sys
import time
from zipfile import ZipFile

from prepared_release import restore

ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")
CORE = "libstremio_core_kotlin.so"
FFMPEG = "libffmpegJNI.so"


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
            if job["name"] in missing and job["conclusion"] in ("failure", "cancelled", "timed_out"):
                raise SystemExit(f"{job['name']} failed")
        print("Waiting for", *missing, flush=True)
        time.sleep(10)
    raise SystemExit("Timed out waiting for native libraries")


def collect(platform):
    repo = os.environ["GITHUB_REPOSITORY"]
    targets = ABIS if platform == "android" else (platform,)
    found = wait_for(repo, os.environ["GITHUB_RUN_ID"], ["native-" + t for t in targets])
    for target in targets:
        directory = Path(".core-cache")
        if platform == "android":
            directory /= target
            names = {CORE, FFMPEG}
        else:
            names = {"stremio_core_kotlin.dll" if platform == "windows" else CORE}
        directory.mkdir(parents=True, exist_ok=True)
        restore(repo, found["native-" + target], names, directory)
        if platform == "android":
            for lib, parent in [(CORE, "core-bridge/build/generated/jniLibs"),
                                (FFMPEG, "playback/build/generated/ffmpegJniLibs")]:
                dest = Path(parent) / target
                dest.mkdir(parents=True, exist_ok=True)
                (directory / lib).replace(dest / lib)


def check_apk(path):
    with ZipFile(path) as apk:
        for abi in ABIS:
            for lib in (CORE, FFMPEG, "libkleer_piececopy.so", "libtorrent4j.so"):
                name = f"lib/{abi}/{lib}"
                if apk.getinfo(name).file_size == 0:
                    raise SystemExit(f"Empty library {name}")


if __name__ == "__main__":
    if sys.argv[1] == "check-apk":
        check_apk(sys.argv[2])
    else:
        collect(sys.argv[1])
