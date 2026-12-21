#!/usr/bin/env bash
# CI counterpart of `scripts/android-build.sh bootstrap` for a GitHub-hosted Ubuntu x86_64 runner. bootstrap is
# pinned to a Linux aarch64 workstation; this lays out the same .toolchains/ tree (see android-env.sh) from the
# runner's tools instead, so android-build.sh and the Gradle build run unchanged:
#   jdk          -> JAVA_HOME from actions/setup-java (Temurin 17)
#   android-sdk  -> the runner's SDK, with platform 35, build-tools 35.0.0 and NDK r27c installed
#   rustup/cargo    Rust 1.85.1 with the three Android targets
#   bin/            the android-clang.sh compiler wrappers (host Clang + NDK sysroot), ld.lld, aapt2, zipalign
# Host packages: clang, lld and llvm (unversioned llvm-ar, llvm-readelf, llvm-strip) from apt.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
tools="$root/.toolchains"
[[ "$(uname -sm)" == "Linux x86_64" ]] || { echo 'ci-toolchains.sh is for Linux x86_64 runners' >&2; exit 2; }
mkdir -p "$tools/bin" "$tools/android-user"

ln -sfn "${JAVA_HOME:?JAVA_HOME must point at JDK 17}" "$tools/jdk"

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?ANDROID_HOME is not set}}"
missing=()
[[ -f "$sdk/platforms/android-35/android.jar" ]] || missing+=("platforms;android-35")
[[ -x "$sdk/build-tools/35.0.0/apksigner" && -x "$sdk/build-tools/35.0.0/aapt2" ]] || missing+=("build-tools;35.0.0")
[[ -f "$sdk/ndk/27.2.12479018/source.properties" ]] || missing+=("ndk;27.2.12479018")
if (( ${#missing[@]} )); then
  "$sdk/cmdline-tools/latest/bin/sdkmanager" --install "${missing[@]}" >/dev/null
fi
ln -sfn "$sdk" "$tools/android-sdk"

# The packaging worker only builds the small C helper and can use the host linker.
if [[ "${1:-}" == --package ]]; then
  ln -sfn /usr/bin/ld.lld "$tools/bin/ld.lld"
else
  case "${KLEER_ABIS:-}" in
    arm64-v8a) targets=aarch64-linux-android ;;
    armeabi-v7a) targets=armv7-linux-androideabi ;;
    x86_64) targets=x86_64-linux-android ;;
    *) targets=aarch64-linux-android,armv7-linux-androideabi,x86_64-linux-android ;;
  esac
  export CARGO_HOME="$tools/cargo" RUSTUP_HOME="$tools/rustup"
  if [[ ! -x "$CARGO_HOME/bin/rustup" ]]; then
    curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y --no-modify-path --profile minimal --default-toolchain none
  fi
  "$CARGO_HOME/bin/rustup" toolchain install 1.85.1 --profile minimal --target "$targets"
  ln -sfn "$RUSTUP_HOME/toolchains/1.85.1-x86_64-unknown-linux-gnu/lib/rustlib/x86_64-unknown-linux-gnu/bin/gcc-ld/ld.lld" "$tools/bin/ld.lld"
fi

for compiler in aarch64-linux-android28-clang armv7a-linux-androideabi28-clang x86_64-linux-android28-clang; do
  ln -sfn ../../scripts/android-clang.sh "$tools/bin/$compiler"
done
ln -sfn "$sdk/build-tools/35.0.0/aapt2" "$tools/bin/aapt2"
ln -sfn "$sdk/build-tools/35.0.0/zipalign" "$tools/bin/zipalign"
echo "Toolchains ready in $tools"
