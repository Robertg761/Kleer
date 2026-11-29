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
  mkdir -p "$KLEER_ROOT/core-bridge/build/generated/jniLibs/$abi"
  # KLEER_CORE_CACHE (release workflow): a folder of libraries already built from exactly these Rust sources,
  # keyed by their hash. A hit skips cargo; a miss builds and stores the library there.
  cached="${KLEER_CORE_CACHE:-}${KLEER_CORE_CACHE:+/$abi/libstremio_core_kotlin.so}"
  if [[ -n "$cached" && -f "$cached" ]]; then
    echo "Stremio core for $abi from the build cache"
    cp "$cached" "$KLEER_ROOT/core-bridge/build/generated/jniLibs/$abi/"
    continue
  fi
  cargo build --locked --manifest-path "$KLEER_ROOT/vendor/stremio-core-kotlin/Cargo.toml" \
    -p stremio-core-kotlin --release --target "$target"
  cp "$CARGO_TARGET_DIR/$target/release/libstremio_core_kotlin.so" "$KLEER_ROOT/core-bridge/build/generated/jniLibs/$abi/"
  if [[ -n "$cached" ]]; then mkdir -p "$(dirname "$cached")"; cp "$CARGO_TARGET_DIR/$target/release/libstremio_core_kotlin.so" "$cached"; fi
done
