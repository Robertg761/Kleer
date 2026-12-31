#!/usr/bin/env bash
set -euo pipefail
# The macOS host test uses the local JDK and SDK, before Linux overrides.
if [[ "${1:-}" == test-core ]]; then
  shift
  exec "$(dirname "$0")/test-native-host.sh" "$@"
fi
source "$(dirname "$0")/android-env.sh"
doctor() {
  local failed=0
  printf 'Host: %s; Java/Rust/Clang: native; Android aapt2/zipalign: x86_64 via userspace QEMU\n' "$(uname -m)"
  for spec in 'Java:jdk/bin/java' 'Rust:cargo/bin/rustc' 'QEMU:host/usr/bin/qemu-x86_64' 'aapt2:bin/aapt2' 'Android platform:android-sdk/platforms/android-35/android.jar' 'NDK:android-sdk/ndk/27.2.12479018/source.properties'; do
    name="${spec%%:*}"; path="$KLEER_TOOLCHAINS/${spec#*:}"
    # x86_64 hosts run Google's aapt2 and zipalign directly; only other hosts need the emulator helper.
    if [[ "$name" == QEMU && "$(uname -m)" == x86_64 ]]; then continue; fi
    if [[ ! -f "$path" ]]; then echo "Missing $name: $path" >&2; failed=1; fi
  done
  (( failed == 0 )) || return 1
  "$JAVA_HOME/bin/java" -version || return 1
  cargo --version || return 1
  rustc --version || return 1
  "$KLEER_TOOLCHAINS/bin/aapt2" version || return 1
  mkdir -p "$KLEER_TOOLCHAINS/probes"
  for compiler in aarch64-linux-android28-clang armv7a-linux-androideabi28-clang x86_64-linux-android28-clang; do
    "$KLEER_TOOLCHAINS/bin/$compiler" "$KLEER_ROOT/scripts/tests/android-toolchain-probe.c" \
      -shared -fPIC -Wl,--no-undefined -llog -o "$KLEER_TOOLCHAINS/probes/$compiler.so" || return 1
    echo "Android compile/link passed: $compiler"
  done
  if command -v adb >/dev/null; then adb devices; else echo 'Instrumentation unavailable: adb/device not provisioned (APK compilation is supported).'; fi
}
gradle() {
  mkdir -p "$KLEER_TOOLCHAINS"
  # Use the same advisory lock on Linux and macOS, where the flock CLI is absent.
  python3 -c '
import fcntl
import subprocess
import sys

with open(sys.argv[1], "a") as lock:
    fcntl.flock(lock, fcntl.LOCK_EX)
    sys.exit(subprocess.call(sys.argv[2:]))
' "${KLEER_GRADLE_LOCK:-$KLEER_TOOLCHAINS/gradle-build.lock}" "$KLEER_ROOT/gradlew" -p "$KLEER_ROOT" --no-daemon \
    "-Pandroid.aapt2FromMavenOverride=$KLEER_TOOLCHAINS/bin/aapt2" "$@"
}
export_foundation() {
  python3 "$KLEER_ROOT/scripts/export-foundation.py" --aapt2 "$KLEER_TOOLCHAINS/bin/aapt2"
}
# The minified build onto one device, over the copy already there so its addons, accounts and history stay, then
# compiled ahead of time. A sideloaded app otherwise runs interpreted until the device's idle maintenance reaches
# it: on a Google TV Streamer that alone took vertical navigation from about 1% of frames late to 12%.
install_release() {
  local serial="${ANDROID_SERIAL:?Set ANDROID_SERIAL to the device, for example 192.168.2.141:5555}"
  local abi
  abi="$(adb -s "$serial" shell getprop ro.product.cpu.abi | tr -d '\r')"
  [[ -n "$abi" ]] || { echo "No answer from $serial" >&2; return 1; }
  KLEER_ABIS="$abi" gradle :app:assembleRelease
  adb -s "$serial" install -r "$KLEER_ROOT/app/build/outputs/apk/release/app-release.apk"
  adb -s "$serial" shell cmd package compile -m speed -f app.kleer
}
case "${1:-assemble}" in
  doctor) doctor ;;
  bootstrap) exec python3 "$KLEER_ROOT/scripts/bootstrap-toolchains.py" ;;
  native) exec "$KLEER_ROOT/scripts/build-native.sh" ;;
  assemble) doctor; gradle :app:assembleDebug; export_foundation ;;
  # Minified build for everyday use on one device, e.g. KLEER_ABIS=arm64-v8a scripts/android-build.sh assemble-release
  assemble-release) doctor; gradle :app:assembleRelease; ls -l "$KLEER_ROOT/app/build/outputs/apk/release/" ;;
  install-release) install_release ;;
  test) doctor; gradle testDebugUnitTest ;;
  verify-build)
    doctor
    python3 -m unittest discover -s "$KLEER_ROOT/scripts/tests"
    python3 -m unittest discover -s "$KLEER_ROOT/fixtures/tests"
    gradle testDebugUnitTest :app:assembleDebug
    export_foundation
    "$KLEER_ROOT/scripts/test-native-host.sh"
    echo "Build checks passed. Android runtime remains unverified; run verify-foundation with an attached device."
    ;;
  verify-foundation)
    "$KLEER_ROOT/scripts/android-build.sh" verify-build
    exec python3 "$KLEER_ROOT/scripts/verify-foundation.py"
    ;;
  verify-core)
    doctor
    "$KLEER_ROOT/scripts/build-native.sh"
    gradle :app:assembleDebug :core-bridge:connectedDebugAndroidTest
    python3 "$KLEER_ROOT/scripts/inspect-apk.py" "$KLEER_ROOT/app/build/outputs/apk/debug/app-debug.apk"
    ;;
  inspect) shift; exec python3 "$KLEER_ROOT/scripts/inspect-apk.py" "$@" ;;
  gradle) shift; gradle "$@" ;;
  *) echo 'Usage: scripts/android-build.sh {bootstrap|doctor|native|assemble|assemble-release|install-release|test|test-core|verify-build|verify-foundation|verify-core|inspect APK|gradle ARGS...}' >&2; exit 2 ;;
esac
