#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$(readlink -f "$0")")/android-env.sh"
tool="$(basename "$0")"
exec env LD_LIBRARY_PATH="$KLEER_TOOLCHAINS/host/usr/lib" \
  "$KLEER_TOOLCHAINS/host/usr/bin/qemu-x86_64" -L "$KLEER_TOOLCHAINS/x86-root" \
  "$ANDROID_HOME/build-tools/35.0.0/$tool" "$@"
