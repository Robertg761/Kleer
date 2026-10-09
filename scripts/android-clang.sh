#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$(readlink -f "$0")")/android-env.sh"
case "$(basename "$0")" in
  aarch64-linux-android28-clang) target=aarch64-linux-android28 ;;
  armv7a-linux-androideabi28-clang) target=armv7a-linux-androideabi28 ;;
  x86_64-linux-android28-clang) target=x86_64-linux-android28 ;;
  *) echo 'Invoke through an Android target compiler symlink' >&2; exit 2 ;;
esac
ndk_host="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
exec /usr/bin/clang --target="$target" --sysroot="$ndk_host/sysroot" \
  -resource-dir="$ndk_host/lib/clang/18" --ld-path="$KLEER_TOOLCHAINS/bin/ld.lld" \
  -Wl,-z,max-page-size=16384 "$@"
