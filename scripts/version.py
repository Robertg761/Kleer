"""Prints Kleer's version (X.Y.Z) from app/build.gradle.kts, for the release workflow."""
import pathlib
import re
import sys

def version():
    text = (pathlib.Path(__file__).resolve().parent.parent / 'app/build.gradle.kts').read_text()
    match = re.search(r'^val kleerVersion = "([0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3})"$', text, re.M)
    if not match:
        raise ValueError('app/build.gradle.kts has no `val kleerVersion = "X.Y.Z"` line')
    return match[1]

if __name__ == '__main__':
    print(version())
    sys.exit(0)
