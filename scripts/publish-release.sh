#!/usr/bin/env bash
set -euo pipefail
{ cat RELEASE_NOTES.md; printf '\n<!-- downloads -->\n\n---\n\n'; } > notes.md
cat >> notes.md <<'EOF'
**Android (TV and phone):** `kleer-android-*.apk` (arm64, armv7, x86_64), one APK for both. Signed with the same key as local builds, so `adb install -r` keeps the app's data.

**Windows:** `*.msi` installs for the current user (Start menu entry); the `.zip` runs from any folder (`Kleer\Kleer.exe`).

**macOS (Apple Silicon):** Open `*-macos-arm64.dmg` and drag Kleer to Applications. This build is ad-hoc signed and has no Apple notarization. macOS may block it on first launch.
EOF
if [[ -f scripts/kleer-macos.pub ]]; then
  cat >> notes.md <<'EOF'
After installing this version, use **Settings → App updates → Check for updates** in Kleer. Kleer verifies each update before asking you to restart. The `appcast.xml` file is for the updater.
EOF
fi
cat >> notes.md <<'EOF'

**Linux:** needs libmpv from the system (Arch: `mpv`, Debian/Ubuntu: `libmpv2`). Unpack the `.tar.gz` and run `./install.sh`, or install the `.deb`.
EOF
# SHA256SUMS from the digests GitHub computed for the uploaded files.
id=$(gh api "repos/$GITHUB_REPOSITORY/releases?per_page=30" --jq ".[] | select(.tag_name == \"v$VERSION\") | .id" | head -1)
gh api "repos/$GITHUB_REPOSITORY/releases/$id/assets?per_page=100" \
  --jq '.[] | select(.name != "SHA256SUMS") | "\(.digest | sub("^sha256:"; ""))  \(.name)"' > SHA256SUMS
cat SHA256SUMS
python3 - <<'PYTHON'
import os
from pathlib import Path
import re
import sys
sys.path.insert(0, "scripts")
from prepared_release import packages

expected = set().union(*packages(os.environ["VERSION"]).values())
for line in Path("SHA256SUMS").read_text().splitlines():
    digest, name = line.split("  ", 1)
    if not re.fullmatch("[0-9a-f]{64}", digest) or name not in expected:
        raise SystemExit(f"Invalid release asset or digest for {name}")
    expected.remove(name)
if expected:
    raise SystemExit(f"Missing release assets: {sorted(expected)}")
PYTHON
if [[ "${PREPARED:-}" == true ]]; then
  (cd dist/prepared && sha256sum --check ../../SHA256SUMS)
fi
gh release upload "v$VERSION" SHA256SUMS --clobber --repo "$GITHUB_REPOSITORY"
gh release edit "v$VERSION" --repo "$GITHUB_REPOSITORY" --target "$GITHUB_SHA" --title "Kleer $VERSION" \
  --notes-file notes.md --draft=false --latest
