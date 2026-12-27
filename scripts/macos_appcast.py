"""Sign and validate the Mac release using Sparkle's own tools. Run after packaging."""
import base64
import binascii
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET


SPARKLE = "{http://www.andymatuschak.org/xml-namespaces/sparkle}"
ROOT = Path(__file__).resolve().parents[1]
TOOLS = ROOT / "desktop/build/sparkle/distribution/bin"
RELEASE = ROOT / "dist/release"


def validate_feed(feed, version, url, size):
    """generate_appcast may succeed with a warning and omit the DMG signature on key mismatch."""
    major, minor, patch = version.split(".")
    build = f"{int(major) + 1}.{minor}.{patch}"
    channel = ET.parse(feed).find("channel")
    if channel is None or channel.findtext(SPARKLE + "bundleIdentifier") != "app.kleer.desktop":
        raise ValueError("Wrong Sparkle bundle identifier")
    items = channel.findall("item")
    if len(items) != 1:
        raise ValueError("Expected exactly one update")
    item = items[0]
    if (item.findtext(SPARKLE + "version") != build or
            item.findtext(SPARKLE + "shortVersionString") != version or
            item.findtext(SPARKLE + "hardwareRequirements") != "arm64"):
        raise ValueError("Wrong Mac update version or architecture")
    files = item.findall("enclosure")
    if len(files) != 1 or files[0].get("url") != url or files[0].get("length") != str(size):
        raise ValueError("Unexpected Mac update URL or size")
    signature = files[0].get(SPARKLE + "edSignature")
    if not signature:
        raise ValueError("Missing DMG signature. Check that the Sparkle keys match.")
    return signature


def sign(version):
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise ValueError("Invalid Kleer version")
    key = os.environ.pop("KLEER_SPARKLE_PRIVATE_KEY", "").strip()
    try:
        if len(base64.b64decode(key, validate=True)) != 32:
            raise ValueError("Expected a 32-byte Sparkle signing seed")
    except (ValueError, binascii.Error):
        raise SystemExit("Missing or invalid KLEER_SPARKLE_PRIVATE_KEY") from None

    def run(tool, *args):
        # Do not expose the private key in command arguments, files or the child environment.
        subprocess.run([TOOLS / tool, "--ed-key-file", "-", *args], input=key.encode(), check=True)

    dmg = RELEASE / f"kleer-desktop-{version}-macos-arm64.dmg"
    prefix = f"https://github.com/Robertg761/Kleer/releases/download/v{version}/"
    # generate_appcast consumes every archive in its input directory. Keep stale builds and non-Mac assets out.
    with tempfile.TemporaryDirectory(dir=RELEASE.parent) as temp:
        stage = Path(temp)
        os.link(dmg, stage / dmg.name)
        shutil.copyfile(ROOT / "RELEASE_NOTES.md", stage / (dmg.stem + ".md"))
        run("generate_appcast", "--maximum-deltas", "0", "--embed-release-notes",
            "--download-url-prefix", prefix, stage)
        feed = stage / "appcast.xml"
        signature = validate_feed(feed, version, prefix + dmg.name, dmg.stat().st_size)
        run("sign_update", "--verify", feed)
        run("sign_update", "--verify", dmg, signature)
        feed.replace(RELEASE / feed.name)


if __name__ == "__main__":
    sign(sys.argv[1])
