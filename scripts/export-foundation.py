#!/usr/bin/env python3
"""Inspect and publish a local debug APK and exact build evidence into ignored dist/."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
NOTICES = {
    "THIRD_PARTY_NOTICES.md": "THIRD_PARTY_NOTICES.md",
    "STREMIO_CORE_LICENSE.md": "vendor/stremio-core-kotlin/CORE_LICENSE.md",
    "STREMIO_BRIDGE_LICENSE.md": "vendor/stremio-core-kotlin/stremio-core-kotlin/LICENSE.md",
    "STREMIO_PROTOBUF_LICENSE.md": "vendor/stremio-core-kotlin/stremio-core-protobuf/LICENSE.md",
    "APACHE-2.0.txt": "vendor/licenses/APACHE-2.0.txt",
    "MANROPE-OFL.txt": "vendor/licenses/MANROPE-OFL.txt",
    "FFMPEG_LGPL-2.1.txt": "vendor/media3-decoder-ffmpeg/FFMPEG-COPYING.LGPLv2.1",
}
# The complete pinned torrent notice inventory is packaged by the playback module.
# Keep export validation tied to its explicit manifest, not to a permissive glob.
for line in (ROOT / "vendor/licenses/torrent/SHA256SUMS").read_text().splitlines():
    _, filename = line.split(maxsplit=1)
    if Path(filename).name != filename:
        raise ValueError("Invalid torrent notice inventory path")
    NOTICES[f"torrent/{filename}"] = f"vendor/licenses/torrent/{filename}"
NOTICES["torrent/SHA256SUMS"] = "vendor/licenses/torrent/SHA256SUMS"


def inspect_notices(apk):
    with zipfile.ZipFile(apk) as archive:
        for bundled, source in NOTICES.items():
            try:
                contents = archive.read(f"assets/third_party/{bundled}")
            except KeyError as error:
                raise ValueError(f"APK missing bundled notice: {bundled}") from error
            if contents != (ROOT / source).read_bytes():
                raise ValueError(f"APK bundled notice differs from source: {bundled}")


def output(*arguments):
    return subprocess.check_output([str(arg) for arg in arguments], text=True, cwd=ROOT)


def export(apk, destination, aapt2):
    # Stage first so a failed inspection never replaces the previously delivered APK.
    destination.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".foundation-", dir=destination) as temporary:
        staged = Path(temporary)
        target = staged / "kleer-foundation-debug.apk"
        shutil.copyfile(apk, target)
        native = output("python3", ROOT / "scripts/inspect-apk.py", target)
        native += output("python3", ROOT / "scripts/verify-torrent-dependencies.py",
                         ROOT / "vendor/libtorrent4j/2.1.0-39.json", "--apk", target)
        badging = output(aapt2, "dump", "badging", target)
        manifest = output(aapt2, "dump", "xmltree", target, "--file", "AndroidManifest.xml")
        for required in ("package: name='app.kleer'", "minSdkVersion:'28'", "targetSdkVersion:'35'",
                         "launchable-activity:", "leanback-launchable-activity:"):
            if required not in badging:
                raise ValueError(f"APK manifest evidence missing: {required}")
        inspect_notices(target)
        digest = hashlib.sha256(target.read_bytes()).hexdigest()
        (staged / "kleer-foundation-debug.apk.sha256").write_text(f"{digest}  kleer-foundation-debug.apk\n")
        (staged / "foundation-manifest.txt").write_text(badging + "\n" + manifest)
        (staged / "foundation-native.txt").write_text(native)
        record = {
            "createdUtc": datetime.now(timezone.utc).isoformat(),
            "artifact": target.name, "sha256": digest, "bytes": target.stat().st_size,
            "sourceCommit": output("git", "rev-parse", "HEAD").strip(),
            "workingTreeDirty": bool(output("git", "status", "--porcelain").strip()),
            "sourcePins": {"stremio-core-kotlin": "2a8083f1026603e7c49f104473340d110902a72c",
                           "stremio-core": "9a827fdd6f319ba3c22a96436c5f61292cb24ff1"},
            "abis": ["arm64-v8a", "armeabi-v7a", "x86_64"],
            "bundledNotices": list(NOTICES),
            "inspection": "Manifest phone/TV launchers, API 28/35, required core/torrent/copier ABIs, 64-bit ELF LOAD/RELRO 16 KiB, ARMv7 LOAD 4 KiB and all-ABI APK ZIP 16 KiB alignment passed",
            "runtime": "Not established by assembly; see separate device report with matching APK SHA-256",
        }
        (staged / "foundation-build.json").write_text(json.dumps(record, indent=2) + "\n")
        for file in staged.iterdir():
            os.replace(file, destination / file.name)
    print(f"Foundation APK: {destination / target.name}\nSHA-256: {digest}")
    print("Build/manifest/native evidence exported. Android runtime and full parity are not established by assembly.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, default=ROOT / "app/build/outputs/apk/debug/app-debug.apk")
    parser.add_argument("--dist", type=Path, default=ROOT / "dist")
    parser.add_argument("--aapt2", type=Path, required=True)
    args = parser.parse_args()
    export(args.apk, args.dist, args.aapt2)
