"""Build and check the drag-to-install window without running Finder."""
from pathlib import Path
import sys

from dmgbuild import build_dmg
from ds_store import DSStore
from mac_alias import Alias


# Finder measures icon centers in points from the top left of the background.
ICONS = {"Kleer.app": (128, 154), "Applications": (432, 154)}


def build(app, background, destination):
    build_dmg(destination, "Kleer", settings={
        "format": "UDZO",
        "files": [app],
        "symlinks": {"Applications": "/Applications"},
        "background": background,
        "window_rect": ((240, 200), (560, 300)),
        "icon_locations": ICONS,
        "icon_size": 112,
        "text_size": 14,
    })


def verify(volume):
    link = volume / "Applications"
    if not link.is_symlink() or link.readlink() != Path("/Applications"):
        raise SystemExit("Missing or incorrect Applications shortcut in the DMG")
    with DSStore.open(str(volume / ".DS_Store"), "r") as store:
        if store["."]["icvl"] != (b"type", b"icnv"):
            raise SystemExit("The DMG must open in icon view")
        view = store["."]["icvp"]
        background = volume / ".background.tiff"
        if (view["backgroundType"] != 2 or not background.is_file() or
                Alias.from_bytes(view["backgroundImageAlias"]).target.filename != background.name):
            raise SystemExit("Missing installation instructions in the DMG")
        for name, position in ICONS.items():
            if store[name]["Iloc"] != position:
                raise SystemExit(f"Incorrect position for {name} in the DMG")


if __name__ == "__main__":
    if sys.argv[1] == "build":
        build(*sys.argv[2:])
    elif sys.argv[1] == "verify":
        verify(Path(sys.argv[2]))
    else:
        raise SystemExit("Expected build or verify")
