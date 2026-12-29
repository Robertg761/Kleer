#!/usr/bin/env bash
# Builds Kleer's native libraries for Linux x64 or Apple Silicon:
#   libstremio_core_kotlin.$ext  the pinned Stremio core and its JNI bridge (vendor/stremio-core-kotlin)
#   libkleer_piececopy.$ext      the torrent piece-copy JNI helper (playback/src/main/cpp/piece_copy.c)
#   libkleer_video.dylib         the macOS libmpv and Core Animation bridge (desktop/native/macos-video.m)
# Uses the workspace toolchains (scripts/android-env.sh) when they are bootstrapped; otherwise (CI) JAVA_HOME and a
# Rust 1.85.1 toolchain on PATH. Windows uses build-native.ps1.
set -euo pipefail
desktop="$(cd "$(dirname "$0")/.." && pwd)"
root="$(cd "$desktop/.." && pwd)"
if [[ "$(uname)" == Linux && -x "$root/.toolchains/cargo/bin/cargo" ]]; then
  source "$root/scripts/android-env.sh"
else
  export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$root/vendor/stremio-core-kotlin/target}"
  export RUSTUP_TOOLCHAIN="${RUSTUP_TOOLCHAIN:-1.85.1}"
  export CARGO_PROFILE_RELEASE_LTO="${CARGO_PROFILE_RELEASE_LTO:-false}" CARGO_PROFILE_RELEASE_DEBUG="${CARGO_PROFILE_RELEASE_DEBUG:-0}"
fi
host="$(rustc -vV | sed -n 's/^host: //p')"
platform=linux-x64
ext=so
jni=linux
jobs="$(getconf _NPROCESSORS_ONLN)"
if [[ "$host" == aarch64-apple-darwin ]]; then
  platform=macos-arm64
  ext=dylib
  jni=darwin
  # Use the same deployment target for the C, Objective-C and Rust objects.
  export MACOSX_DEPLOYMENT_TARGET=12.0
  # With the macOS 27 tools, stripping can misalign the Mach-O string pool in
  # both Rust proc macros and the JNI library. Keep release debug info off
  # above, but leave the linker's layout intact.
  export CARGO_PROFILE_RELEASE_STRIP=none
  if [[ ! -f "$desktop/build/appResources/$platform/libmpv.2.dylib" ]]; then
    bash "$desktop/scripts/mac-libs.sh"
  fi
fi
out="$desktop/build/appResources/$platform"
work="$desktop/build/native"
mkdir -p "$out" "$work"

# The bridge logs through Android's liblog; on the desktop those calls go to a no-op.
cc -c -fPIC -O2 "$desktop/native/android-log-stub.c" -o "$work/android-log-stub.o"
target_env="CARGO_TARGET_$(echo "$host" | tr 'a-z-' 'A-Z_')_RUSTFLAGS"
export "$target_env=-C link-arg=$work/android-log-stub.o"
export CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-$jobs}"
# KLEER_CORE_CACHE (release workflow): the library already built from exactly these Rust sources, keyed by their hash.
cached="${KLEER_CORE_CACHE:-}${KLEER_CORE_CACHE:+/libstremio_core_kotlin.$ext}"
if [[ -n "$cached" && -f "$cached" ]]; then
  echo "Stremio core from the build cache"
  install -m 0755 "$cached" "$out/"
else
  cargo build --locked --manifest-path "$root/vendor/stremio-core-kotlin/Cargo.toml" -p stremio-core-kotlin --release --target "$host"
  install -m 0755 "$CARGO_TARGET_DIR/$host/release/libstremio_core_kotlin.$ext" "$out/"
  if [[ -n "$cached" ]]; then mkdir -p "$(dirname "$cached")"; install -m 0755 "$out/libstremio_core_kotlin.$ext" "$cached"; fi
fi

java_home="${JAVA_HOME:?JAVA_HOME must point at a JDK 17}"
cc -shared -fPIC -O2 -I"$java_home/include" -I"$java_home/include/$jni" \
  "$root/playback/src/main/cpp/piece_copy.c" -o "$out/libkleer_piececopy.$ext"
if [[ "$jni" == darwin ]]; then
  clang -O2 -fobjc-arc -Wall -Werror -dynamiclib "$desktop/native/macos-video.m" \
    -I"$java_home/include" -I"$java_home/include/darwin" -L"$java_home/lib" -ljawt \
    -L"$out" -lmpv.2 -Wl,-rpath,@loader_path -framework Foundation -framework QuartzCore -framework IOSurface -framework OpenGL -framework Metal \
    -install_name @rpath/libkleer_video.dylib -o "$out/libkleer_video.dylib"
fi
echo "Native libraries in $out"
