#!/usr/bin/env bash
# CI only. scripts/ci-native.py supplies the same generated files as the two excluded tasks.
set -euo pipefail
source "$(dirname "$0")/android-env.sh"
"$KLEER_ROOT/gradlew" --daemon --parallel --max-workers=4 --build-cache \
  "-Dorg.gradle.jvmargs=-Xmx6g -Dfile.encoding=UTF-8" \
  "-Pandroid.aapt2FromMavenOverride=$KLEER_TOOLCHAINS/bin/aapt2" \
  "-Pkleer.version=${VERSION:?}" "-Pkleer.versionCode=${VERSION_CODE:?}" \
  -x :core-bridge:buildNative -x :playback:buildFfmpegJni "$@"
