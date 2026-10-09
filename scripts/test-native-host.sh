#!/usr/bin/env bash
# Supplemental real-core/JNI lifecycle check; not an Android instrumentation test.
set -euo pipefail
source "$(dirname "$0")/android-env.sh"
host="$(rustc -vV | sed -n 's/^host: //p')"
mkdir -p "$KLEER_TOOLCHAINS/host-test"
/usr/bin/clang -shared -fPIC "$KLEER_ROOT/scripts/tests/android-log-stub.c" -o "$KLEER_TOOLCHAINS/host-test/libandroid-log-stub.so"
cargo build --locked --manifest-path "$KLEER_ROOT/vendor/stremio-core-kotlin/Cargo.toml" \
  -p stremio-core-kotlin --release --target "$host"
export LD_PRELOAD="$KLEER_TOOLCHAINS/host-test/libandroid-log-stub.so${LD_PRELOAD:+:$LD_PRELOAD}"
# Native Cargo output is external to Gradle inputs: always execute JNI tests after rebuilding.
exec "$KLEER_ROOT/scripts/android-build.sh" gradle --rerun-tasks :core-bridge:testDebugUnitTest \
  -x :core-bridge:buildNative "-Pkleer.nativeHostLib=$CARGO_TARGET_DIR/$host/release"
