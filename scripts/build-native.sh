#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/android-env.sh"
IFS=, read -r -a abis <<< "${KLEER_ABIS:-arm64-v8a,armeabi-v7a,x86_64}"
for abi in "${abis[@]}"; do
  case "$abi" in arm64-v8a|armeabi-v7a|x86_64) ;; *) echo "Unsupported ABI: $abi" >&2; exit 2 ;; esac
done
for abi in "${abis[@]}"; do
  case "$abi" in
    arm64-v8a) target=aarch64-linux-android ;;
    armeabi-v7a) target=armv7-linux-androideabi ;;
    x86_64) target=x86_64-linux-android ;;
  esac
  cargo build --locked --manifest-path "$KLEER_ROOT/vendor/stremio-core-kotlin/Cargo.toml" \
    -p stremio-core-kotlin --release --target "$target"
  mkdir -p "$KLEER_ROOT/core-bridge/build/generated/jniLibs/$abi"
  cp "$CARGO_TARGET_DIR/$target/release/libstremio_core_kotlin.so" "$KLEER_ROOT/core-bridge/build/generated/jniLibs/$abi/"
done
