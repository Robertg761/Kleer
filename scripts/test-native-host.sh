#!/usr/bin/env bash
# Supplemental real-core/JNI lifecycle check; not an Android instrumentation test.
set -euo pipefail
KLEER_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [[ "$(uname)" == Darwin ]]; then
  export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 17)}"
  export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
  export RUSTUP_TOOLCHAIN="${RUSTUP_TOOLCHAIN:-1.85.1}"
  export CARGO_PROFILE_RELEASE_LTO=false CARGO_PROFILE_RELEASE_DEBUG=0
  # As in the desktop build, avoid misaligned Mach-O string pools on macOS 27.
  export MACOSX_DEPLOYMENT_TARGET=12.0 CARGO_PROFILE_RELEASE_STRIP=none
  gradle=("$KLEER_ROOT/gradlew" -p "$KLEER_ROOT")
  ext=dylib
else
  source "$KLEER_ROOT/scripts/android-env.sh"
  gradle=("$KLEER_ROOT/scripts/android-build.sh" gradle)
  ext=so
fi

host="$(rustc -vV | sed -n 's/^host: //p')"
provenance="$KLEER_ROOT/scripts/host-jni.py"
sources="$(python3 "$provenance" sources)"
# Isolate Cargo outputs even when a checkout restores files with old timestamps.
export CARGO_TARGET_DIR="$KLEER_ROOT/.toolchains/host-test/$sources"
mkdir -p "$CARGO_TARGET_DIR"
stub="$KLEER_ROOT/scripts/tests/android-log-stub.c"
if [[ "$ext" == dylib ]]; then
  # dyld cannot rely on Linux's LD_PRELOAD. Link the no-op logger directly.
  cc -c -fPIC "$stub" -o "$CARGO_TARGET_DIR/android-log-stub.o"
  export CARGO_ENCODED_RUSTFLAGS="-C"$'\x1f'"link-arg=$CARGO_TARGET_DIR/android-log-stub.o"
else
  /usr/bin/clang -shared -fPIC "$stub" -o "$CARGO_TARGET_DIR/libandroid-log-stub.so"
fi
cargo build --locked --manifest-path "$KLEER_ROOT/vendor/stremio-core-kotlin/Cargo.toml" \
  -p stremio-core-kotlin --release --target "$host"
# Keep the verified copy separate from Cargo's cache so rebuilding repairs a swapped file.
lib="$CARGO_TARGET_DIR/$host/jni"
name="libstremio_core_kotlin.$ext"
mkdir -p "$lib"
install -m 0755 "$CARGO_TARGET_DIR/$host/release/$name" "$lib/$name"
python3 "$provenance" record "$lib/$name" "$sources"
if [[ "$ext" == so ]]; then
  export LD_PRELOAD="$CARGO_TARGET_DIR/libandroid-log-stub.so${LD_PRELOAD:+:$LD_PRELOAD}"
fi

exec "${gradle[@]}" --rerun-tasks :core-bridge:testDebugUnitTest \
  -x :core-bridge:buildNative -x :playback:buildTorrentJni -x :playback:buildFfmpegJni \
  "-Pkleer.nativeHostLib=$lib" "$@"
