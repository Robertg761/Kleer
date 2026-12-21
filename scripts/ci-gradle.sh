#!/usr/bin/env bash
# CI only. The init script joins the native jobs before packaging.
set -euo pipefail
source "$(dirname "$0")/android-env.sh"
cache=--build-cache
if [[ "${COLD:-}" == true ]]; then cache=--no-build-cache; fi
"$KLEER_ROOT/gradlew" --no-daemon --parallel --max-workers=4 "$cache" -I scripts/ci.gradle \
  "-Dorg.gradle.jvmargs=-Xms1g -Xmx8g -XX:+UseParallelGC -XX:ParallelGCThreads=4 -Dfile.encoding=UTF-8" \
  "-Pandroid.aapt2FromMavenOverride=$KLEER_TOOLCHAINS/bin/aapt2" \
  "-Pkleer.version=${VERSION:?}" "-Pkleer.versionCode=${VERSION_CODE:?}" \
  -x :core-bridge:buildNative -x :playback:buildFfmpegJni \
  :app:minifyReleaseWithR8 :app:lintVitalRelease :app:assembleRelease
