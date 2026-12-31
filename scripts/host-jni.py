"""Bind the host test library to both vendored Rust trees and its exact bytes."""

import hashlib
import os
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]


def sources():
    digest = hashlib.sha256()
    for tree in ("stremio-core", "stremio-core-kotlin"):
        for directory, dirs, files in os.walk(ROOT / "vendor" / tree):
            dirs[:] = sorted(d for d in dirs if d not in {"target", "build", ".gradle"})
            for name in sorted(files):
                if name.endswith((".rs", ".proto", ".toml", ".lock")):
                    path = Path(directory) / name
                    digest.update(os.fsencode(path.relative_to(ROOT)) + b"\0")
                    digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def main():
    action, *args = sys.argv[1:]
    current = sources()
    if action == "sources":
        print(current)
        return

    library = Path(args[0])
    stamp = library.with_name(library.name + ".sha256")
    try:
        binary = hashlib.sha256(library.read_bytes()).hexdigest()
        expected = f"{current} {binary}\n"
        if action == "record" and args[1] == current:
            stamp.write_text(expected)
            return
        if action == "verify" and stamp.read_text() == expected:
            return
    except (OSError, UnicodeError):
        pass
    sys.exit("Missing, stale or unverified host JNI library. "
             "Rebuild and run with scripts/test-native-host.sh from this checkout.")


if __name__ == "__main__":
    main()
