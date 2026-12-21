#!/usr/bin/env bash
# Cross-compile only the JNI DLL. The Windows runner loads it with a real JVM.
set -euo pipefail
target=x86_64-pc-windows-gnu
(
  sudo apt-get update -q
  sudo apt-get install -y --no-install-recommends gcc-mingw-w64-x86-64-win32
) &
install_pid=$!
export RUSTUP_TOOLCHAIN=1.85.1
rustup toolchain install "$RUSTUP_TOOLCHAIN" --profile minimal --target "$target"
manifest=vendor/stremio-core-kotlin/Cargo.toml
cargo fetch --locked --manifest-path "$manifest" --target "$target"
wait "$install_pid"
mkdir native-out
x86_64-w64-mingw32-gcc -c -O2 desktop/native/android-log-stub.c -o "$RUNNER_TEMP/log.o"
export CARGO_PROFILE_RELEASE_LTO=false CARGO_PROFILE_RELEASE_DEBUG=0
export CARGO_TARGET_X86_64_PC_WINDOWS_GNU_RUSTFLAGS="-C link-arg=$RUNNER_TEMP/log.o -C link-arg=-static-libgcc"
cargo build --locked --manifest-path "$manifest" -p stremio-core-kotlin --release --target "$target"
dll=vendor/stremio-core-kotlin/target/$target/release/stremio_core_kotlin.dll
x86_64-w64-mingw32-objdump -p "$dll" > "$RUNNER_TEMP/pe.txt"
grep 'DLL Name:' "$RUNNER_TEMP/pe.txt"
grep -q Java_com_stremio_core_Core_revisionNative "$RUNNER_TEMP/pe.txt"
cp "$dll" native-out/
