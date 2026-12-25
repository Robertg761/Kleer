#!/usr/bin/env bash
# Extract the arm64 libraries from a verified IINA distribution for local use.
set -euo pipefail
cd "$(dirname "$0")/.."
out="$PWD/build/appResources/macos-arm64"
mkdir -p "$out"
work="$(mktemp -d)"
image="$PWD/build/IINA.v1.5.2.dmg"
if [[ ! -f "$image" ]]; then
  curl --retry 3 -fLsS https://github.com/iina/iina/releases/download/v1.5.2/IINA.v1.5.2.dmg -o "$work/download"
  image="$work/download"
fi
echo "59f72c0ce3d70f929ced4e4343124705db55fb2aa1acf46d7c8dd1e5b7134b17  $image" | shasum -a 256 -c -
if [[ "$image" == "$work/download" ]]; then
  image="$PWD/build/IINA.v1.5.2.dmg"
  mv "$work/download" "$image"
fi
hdiutil attach -readonly -nobrowse -mountpoint "$work/iina" "$image"
trap 'hdiutil detach "$work/iina"; rmdir "$work"' EXIT
for lib in "$work/iina/IINA.app/Contents/Frameworks/"*.dylib; do
  dest="$out/${lib##*/}"
  lipo "$lib" -thin arm64 -output "$dest"
  chmod u+w "$dest"
  install_name_tool -add_rpath @loader_path "$dest"
  codesign --force --sign - "$dest"
done
