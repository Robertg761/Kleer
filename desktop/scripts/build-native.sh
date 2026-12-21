#!/usr/bin/env bash
# Builds Kleer's two native libraries for this Linux x86_64 host into desktop/build/appResources/linux-x64:
#   libstremio_core_kotlin.so  the pinned Stremio core and its JNI bridge (vendor/stremio-core-kotlin)
#   libkleer_piececopy.so      the torrent piece-copy JNI helper (playback/src/main/cpp/piece_copy.c)
# Uses the workspace toolchains (scripts/android-env.sh) when they are bootstrapped; otherwise (CI) JAVA_HOME and a
# Rust 1.85.1 toolchain on PATH. Windows uses build-native.ps1.
set -euo pipefail
desktop="$(cd "$(dirname "$0")/.." && pwd)"
root="$(cd "$desktop/.." && pwd)"
if [[ -x "$root/.toolchains/cargo/bin/cargo" ]]; then
  source "$root/scripts/android-env.sh"
else
  export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$root/vendor/stremio-core-kotlin/target}"
  export RUSTUP_TOOLCHAIN="${RUSTUP_TOOLCHAIN:-1.85.1}"
  export CARGO_PROFILE_RELEASE_LTO="${CARGO_PROFILE_RELEASE_LTO:-false}" CARGO_PROFILE_RELEASE_DEBUG="${CARGO_PROFILE_RELEASE_DEBUG:-0}"
fi
host="$(rustc -vV | sed -n 's/^host: //p')"
out="$desktop/build/appResources/linux-x64"
work="$desktop/build/native"
mkdir -p "$out" "$work"

# The bridge logs through Android's liblog; on the desktop those calls go to a no-op.
cc -c -fPIC -O2 "$desktop/native/android-log-stub.c" -o "$work/android-log-stub.o"
target_env="CARGO_TARGET_$(echo "$host" | tr 'a-z-' 'A-Z_')_RUSTFLAGS"
flags="-C link-arg=$work/android-log-stub.o"
if [[ "${KLEER_LLD:-}" == 1 ]]; then
  # GCC searches its -B prefix for ld.lld. Use the copy in the pinned Rust toolchain.
  linker_dir="$(rustc --print sysroot)/lib/rustlib/$host/bin/gcc-ld"
  test -x "$linker_dir/ld.lld"
  flags+=" -C link-arg=-B$linker_dir/ -C link-arg=-fuse-ld=lld"
fi
export "$target_env=$flags"
export CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-$(nproc)}"
# KLEER_CORE_CACHE (release workflow): the library already built from exactly these Rust sources, keyed by their hash.
cached="${KLEER_CORE_CACHE:-}${KLEER_CORE_CACHE:+/libstremio_core_kotlin.so}"
if [[ -n "$cached" && -f "$cached" ]]; then
  echo "Stremio core from the build cache"
  install -m 0755 "$cached" "$out/"
else
  cargo build --locked --manifest-path "$root/vendor/stremio-core-kotlin/Cargo.toml" -p stremio-core-kotlin --release --target "$host"
  install -m 0755 "$CARGO_TARGET_DIR/$host/release/libstremio_core_kotlin.so" "$out/"
  if [[ -n "$cached" ]]; then mkdir -p "$(dirname "$cached")"; install -m 0755 "$out/libstremio_core_kotlin.so" "$cached"; fi
fi

java_home="${JAVA_HOME:?JAVA_HOME must point at a JDK 17}"
cc -shared -fPIC -O2 -I"$java_home/include" -I"$java_home/include/linux" \
  "$root/playback/src/main/cpp/piece_copy.c" -o "$out/libkleer_piececopy.so"
echo "Native libraries in $out"
