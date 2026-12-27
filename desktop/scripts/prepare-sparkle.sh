#!/usr/bin/env bash
# Re-extract the framework and signing tools from the same pinned upstream release.
set -euo pipefail
cd "$(dirname "$0")/../.."
version=2.11.1
digest=d1ab0b72bb04127d1bc3c530a65521a69399149c772d18937e4b5a18a73ade98
mkdir -p desktop/build/sparkle
cd desktop/build/sparkle
archive="Sparkle-$version.tar.xz"
if [[ ! -f "$archive" ]]; then
  curl --retry 3 -fsSL --proto '=https' "https://github.com/sparkle-project/Sparkle/releases/download/$version/$archive" -o "$archive.tmp"
  echo "$digest  $archive.tmp" | shasum -a 256 -c -
  mv "$archive.tmp" "$archive"
fi
echo "$digest  $archive" | shasum -a 256 -c -
rm -rf distribution
mkdir distribution
tar -xf "$archive" -C distribution ./Sparkle.framework ./bin/generate_appcast ./bin/generate_keys ./bin/sign_update ./LICENSE
