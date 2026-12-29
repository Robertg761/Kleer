#!/usr/bin/env bash
# Build the Apple Silicon DMG. Only the public half of the update key belongs in this step.
set -euo pipefail
cd "$(dirname "$0")/../.."
version="${1:-$(python3 scripts/version.py)}"
[[ "$(uname -sm)" == "Darwin arm64" && "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
unset KLEER_SPARKLE_PRIVATE_KEY
key=""
if [[ "${GITHUB_ACTIONS:-}" != true ]]; then key="${KLEER_SPARKLE_PUBLIC_KEY:-}"; fi
if [[ -f scripts/kleer-macos.pub && -z "$key" ]]; then
  key="$(cat scripts/kleer-macos.pub)"
  [[ -n "$key" ]] || { echo "Empty Sparkle public key" >&2; exit 1; }
fi
feed="https://github.com/Robertg761/Kleer/releases/latest/download/appcast.xml"
if [[ -n "$key" ]]; then
  [[ "$key" =~ ^[A-Za-z0-9+/]{43}=$ ]] || { echo "Invalid Sparkle public key" >&2; exit 1; }
  desktop/scripts/prepare-sparkle.sh
fi
./gradlew -p desktop -Pkleer.version="$version" test createDistributable

# Stage a clean copy so switching between release and local builds never leaves updater files in Gradle outputs.
work="$(mktemp -d)"
mounted=false
cleanup() {
  if [[ "$mounted" == true ]]; then hdiutil detach "$work/Kleer" || return; fi
  rm -rf "$work"
}
trap cleanup EXIT
app="$work/Kleer.app"
ditto desktop/build/compose/binaries/main/app/Kleer.app "$app"
plist="$app/Contents/Info.plist"
plutil -replace CFBundleShortVersionString -string "$version" "$plist"
plutil -replace LSMinimumSystemVersion -string 12.0 "$plist"
# Declare the app's language independently of the localizations in the runtime and Sparkle.
plutil -replace CFBundleDevelopmentRegion -string en "$plist"
plutil -replace CFBundleLocalizations -json '["en"]' "$plist"
network_usage="Kleer uses your local network to play videos from media servers and connect to local addons."
plutil -replace NSLocalNetworkUsageDescription -string "$network_usage" "$plist"
if [[ -n "$key" ]]; then
  sparkle="$PWD/desktop/build/sparkle/distribution"
  frameworks="$app/Contents/Frameworks"
  ditto "$sparkle/Sparkle.framework" "$frameworks/Sparkle.framework"
  cp "$sparkle/LICENSE" "$app/Contents/Resources/Sparkle-LICENSE.txt"
  clang -fobjc-arc -Wall -Werror -mmacosx-version-min=12.0 -dynamiclib desktop/native/macos-updates.m \
    -F"$sparkle" -framework Cocoa -framework Sparkle -Wl,-rpath,@loader_path \
    -install_name @rpath/libkleer_updates.dylib -o "$frameworks/libkleer_updates.dylib"
  plutil -insert SUFeedURL -string "$feed" "$plist"
  plutil -insert SUPublicEDKey -string "$key" "$plist"
  plutil -insert SUEnableAutomaticChecks -bool YES "$plist"
  plutil -insert SUAllowsAutomaticUpdates -bool NO "$plist"
  plutil -insert SUVerifyUpdateBeforeExtraction -bool YES "$plist"
  plutil -insert SURequireSignedFeed -bool YES "$plist"
  plutil -insert SURequireFeedBundleIdentifier -bool YES "$plist"
  plutil -insert SUSignedFeedFailureExpirationInterval -integer 0 "$plist"
  plutil -insert SUAllowsKeyRotationBeforeExtraction -bool NO "$plist"
fi

# jpackage and Sparkle provide their own nested signatures. Seal the finished outer bundle last.
codesign --force --sign - "$app"
codesign --verify --deep --strict "$app"

# Keep the disk image tools out of the system Python environment.
python3 -m venv "$work/dmg-tools"
python="$work/dmg-tools/bin/python"
"$python" -m pip install --disable-pip-version-check --only-binary=:all: \
  --require-hashes -r desktop/packaging/dmg-requirements.txt
swift desktop/packaging/dmg-background.swift "$work"
mkdir -p dist/release
dest="dist/release/kleer-desktop-$version-macos-arm64.dmg"
"$python" desktop/packaging/dmg.py build "$app" "$work/install.png" "$dest"
hdiutil verify "$dest"
hdiutil attach -readonly -nobrowse -mountpoint "$work/Kleer" "$dest"
mounted=true
"$python" desktop/packaging/dmg.py verify "$work/Kleer"
bundle="$work/Kleer/Kleer.app"
codesign --verify --deep --strict "$bundle"
lipo "$bundle/Contents/MacOS/Kleer" -verify_arch arm64
[[ "$(plutil -extract CFBundleShortVersionString raw "$bundle/Contents/Info.plist")" == "$version" ]]
[[ "$(plutil -extract CFBundleDevelopmentRegion raw "$bundle/Contents/Info.plist")" == en ]]
[[ "$(plutil -extract CFBundleLocalizations.0 raw "$bundle/Contents/Info.plist")" == en ]]
[[ "$(plutil -extract NSLocalNetworkUsageDescription raw "$bundle/Contents/Info.plist")" == "$network_usage" ]]
for lib in libmpv.2 libstremio_core_kotlin libkleer_piececopy libkleer_video libtorrent4j; do
  lipo "$bundle/Contents/app/resources/$lib.dylib" -verify_arch arm64
done
# A valid signature and CPU type alone cannot tell us whether dyld accepts the finished libraries.
"$python" - "$bundle/Contents/app/resources" <<'PY'
import ctypes
from pathlib import Path
import sys

resources = Path(sys.argv[1])
ctypes.CDLL(str(resources / "libstremio_core_kotlin.dylib"))
copier = ctypes.CDLL(str(resources / "libkleer_piececopy.dylib"))
getattr(copier, "Java_app_kleer_playback_torrent_NativePieceCopy_copyInto")
PY
if [[ -n "$key" ]]; then
  [[ "$(plutil -extract SUPublicEDKey raw "$bundle/Contents/Info.plist")" == "$key" ]]
  [[ "$(plutil -extract SUFeedURL raw "$bundle/Contents/Info.plist")" == "$feed" ]]
  for flag in SURequireSignedFeed SURequireFeedBundleIdentifier SUVerifyUpdateBeforeExtraction; do
    [[ "$(plutil -extract "$flag" raw "$bundle/Contents/Info.plist")" == true ]]
  done
  for lib in libkleer_updates.dylib Sparkle.framework/Sparkle Sparkle.framework/Autoupdate Sparkle.framework/Updater.app/Contents/MacOS/Updater; do
    lipo "$bundle/Contents/Frameworks/$lib" -verify_arch arm64
  done
fi
