#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/android-env.sh"
# The copier is independent of core JNI and always supplies all supported ABIs.
for abi in arm64-v8a armeabi-v7a x86_64; do
  case "$abi" in
    arm64-v8a) compiler=aarch64-linux-android28-clang ;;
    armeabi-v7a) compiler=armv7a-linux-androideabi28-clang ;;
    x86_64) compiler=x86_64-linux-android28-clang ;;
  esac
  output="$KLEER_ROOT/playback/build/generated/torrentJniLibs/$abi"
  mkdir -p "$output"
  "$KLEER_TOOLCHAINS/bin/$compiler" \
    "$KLEER_ROOT/playback/src/main/cpp/piece_copy.c" \
    -std=c11 -O2 -Wall -Wextra -Werror -fPIC -fvisibility=hidden -shared \
    -Wl,--no-undefined -Wl,--build-id=sha1 -Wl,-soname,libkleer_piececopy.so \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    -Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack \
    -o "$output/libkleer_piececopy.so.tmp"
  mv "$output/libkleer_piececopy.so.tmp" "$output/libkleer_piececopy.so"
done
