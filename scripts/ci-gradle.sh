#!/usr/bin/env bash
# CI only. The init script joins the native jobs before packaging.
set -euo pipefail
# Resolve the wrapper and root plugins while the SDK and compilers install.
mkdir -p .toolchains/android-user
ln -sfn "$JAVA_HOME" .toolchains/jdk
export KLEER_READY="$RUNNER_TEMP/kleer-android-ready"
(
  if scripts/ci-setup-android.sh --package; then
    touch "$KLEER_READY"
  else
    touch "$KLEER_READY.failed"
    exit 1
  fi
) &
setup=$!
source "$(dirname "$0")/android-env.sh"
cache=--build-cache
if [[ "${COLD:-}" == true ]]; then cache=--no-build-cache; fi
tasks=(:app:minifyReleaseWithR8 :app:assembleRelease -x :app:lintVitalRelease)
if [[ "$KLEER_PLATFORM" == lint ]]; then tasks=(:app:lintVitalRelease); fi
"$KLEER_ROOT/gradlew" --no-daemon --parallel --max-workers=4 "$cache" -I scripts/ci.gradle \
  "-Dorg.gradle.jvmargs=-Xms2g -Xmx9g -XX:NewRatio=2 -XX:+UseParallelGC -XX:ParallelGCThreads=4 -Dfile.encoding=UTF-8" \
  "-Pandroid.aapt2FromMavenOverride=$KLEER_TOOLCHAINS/bin/aapt2" \
  "-Pkleer.version=${VERSION:?}" "-Pkleer.versionCode=${VERSION_CODE:?}" \
  -x :core-bridge:buildNative -x :playback:buildFfmpegJni \
  "${tasks[@]}"
wait "$setup"
