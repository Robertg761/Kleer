#!/usr/bin/env bash
# Build a locally signed Apple Silicon app and disk image.
set -euo pipefail
cd "$(dirname "$0")/../.."
version="${1:-$(python3 scripts/version.py)}"
[[ "$(uname -sm)" == "Darwin arm64" && "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
./gradlew -p desktop -Pkleer.version="$version" test createDistributable
app="desktop/build/compose/binaries/main/app/Kleer.app"
plutil -replace CFBundleShortVersionString -string "$version" "$app/Contents/Info.plist"
codesign --force --deep --sign - "$app"
codesign --verify --deep --strict "$app"
mkdir -p dist/release
dest="dist/release/kleer-desktop-$version-macos-arm64.dmg"
hdiutil create -ov -format UDZO -volname Kleer -srcfolder "$(dirname "$app")" "$dest"
hdiutil verify "$dest"
mount="$(mktemp -d)"
hdiutil attach -readonly -nobrowse -mountpoint "$mount/Kleer" "$dest"
trap 'hdiutil detach "$mount/Kleer"; rmdir "$mount"' EXIT
bundle="$mount/Kleer/Kleer.app"
codesign --verify --deep --strict "$bundle"
lipo "$bundle/Contents/MacOS/Kleer" -verify_arch arm64
[[ "$(plutil -extract CFBundleShortVersionString raw "$bundle/Contents/Info.plist")" == "$version" ]]
for lib in libmpv.2 libstremio_core_kotlin libkleer_piececopy libtorrent4j; do
  lipo "$bundle/Contents/app/resources/$lib.dylib" -verify_arch arm64
done
