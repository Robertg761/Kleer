"""Restore a successful release-candidate build of this exact main commit."""
import hashlib
import json
import os
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import zipfile

from version import version


def packages(v):
    linux = f"kleer-desktop-{v}-linux-x86_64"
    windows = f"kleer-desktop-{v}-windows-x64"
    return {
        "kleer-android": {f"kleer-android-{v}.apk"},
        "kleer-desktop-linux": {linux + ".tar.gz", linux + ".deb"},
        "kleer-desktop-windows": {windows + ".msi", windows + ".zip"},
    }


def find_build(repo, sha, expected):
    def api(path):
        return json.loads(subprocess.check_output(["gh", "api", f"repos/{repo}/actions/{path}"]))

    runs = api(f"workflows/release.yml/runs?branch=release-candidate&event=push&status=success&head_sha={sha}")
    for run in runs["workflow_runs"]:
        if not (run["head_sha"] == sha and run["head_branch"] == "release-candidate"
                and run["event"] == "push" and run["conclusion"] == "success"
                and (run.get("head_repository") or {}).get("full_name") == repo):
            continue
        artifacts = api(f"runs/{run['id']}/artifacts")["artifacts"]
        artifacts = [a for a in artifacts if not a["name"].startswith("native-")]
        if (len(artifacts) == len(expected) and {a["name"] for a in artifacts} == expected
                and all(not a["expired"] and a.get("digest") for a in artifacts)):
            print(f"Using release-candidate run {run['id']} for {sha}")
            return artifacts
    return []


def restore(repo, artifact, names, destination):
    with tempfile.TemporaryFile() as archive:
        # GitHub can list an artifact briefly before its download endpoint is ready.
        for attempt in range(5):
            try:
                subprocess.run(["gh", "api", f"repos/{repo}/actions/artifacts/{artifact['id']}/zip"],
                               stdout=archive, check=True)
                break
            except subprocess.CalledProcessError:
                if attempt == 4:
                    raise
                archive.seek(0)
                archive.truncate()
                time.sleep(2 ** (attempt + 1))
        archive.seek(0)
        digest = hashlib.file_digest(archive, "sha256").hexdigest()
        if artifact["digest"] != f"sha256:{digest}":
            raise ValueError(f"Digest mismatch for {artifact['name']}")
        with zipfile.ZipFile(archive) as bundle:
            if sorted(bundle.namelist()) != sorted(names):
                raise ValueError(f"Unexpected files in {artifact['name']}")
            for name in names:
                if not bundle.getinfo(name).file_size:
                    raise ValueError(f"Empty package {name}")
                with bundle.open(name) as source, (destination / name).open("xb") as target:
                    shutil.copyfileobj(source, target)


def main():
    repo = os.environ["GITHUB_REPOSITORY"]
    expected = packages(version())
    try:
        artifacts = find_build(repo, os.environ["GITHUB_SHA"], set(expected))
    except subprocess.CalledProcessError:
        print("::warning::Candidate lookup unavailable. Building from source.")
        return
    if not artifacts:
        print("No complete candidate for this commit. Building from source.")
        return
    destination = Path("dist/prepared")
    destination.mkdir(parents=True)
    with ThreadPoolExecutor(max_workers=3) as pool:
        jobs = [pool.submit(restore, repo, a, expected[a["name"]], destination) for a in artifacts]
        for job in jobs:
            job.result()
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print("ready=true", file=output)


if __name__ == "__main__":
    main()
