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
# Intrinsic headers must match the executing compiler's builtins. Keep the NDK
# resource directory for Android compiler-rt, but exclude its older headers.
clang_headers="$(/usr/bin/clang -print-resource-dir)/include"
cxx=()
for a in "$@"; do [[ "$a" == "c++" || "$a" == *.cc || "$a" == *.cpp ]] && cxx=(-nostdinc++ -isystem "$ndk_host/sysroot/usr/include/c++/v1") && break; done
# The NDK's runtime (compiler-rt builtins, libunwind) explicitly: some distributions' Clang (Ubuntu's, on CI) default
# to libgcc for every target, which the NDK does not ship.
exec /usr/bin/clang --target="$target" --sysroot="$ndk_host/sysroot" \
  -resource-dir="$ndk_host/lib/clang/18" -nobuiltininc "${cxx[@]}" -isystem "$clang_headers" \
  --rtlib=compiler-rt --unwindlib=libunwind \
  --ld-path="$KLEER_TOOLCHAINS/bin/ld.lld" \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 "$@"
