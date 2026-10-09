#!/usr/bin/env bash
# Source this file; every mutable tool/cache directory stays inside the workspace.
KLEER_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export KLEER_ROOT KLEER_TOOLCHAINS="${KLEER_TOOLCHAINS:-$KLEER_ROOT/.toolchains}"
export JAVA_HOME="$KLEER_TOOLCHAINS/jdk"
export ANDROID_HOME="$KLEER_TOOLCHAINS/android-sdk" ANDROID_SDK_ROOT="$KLEER_TOOLCHAINS/android-sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"
export CARGO_HOME="$KLEER_TOOLCHAINS/cargo" RUSTUP_HOME="$KLEER_TOOLCHAINS/rustup"
export RUSTUP_TOOLCHAIN=1.85.1
export GRADLE_USER_HOME="$KLEER_TOOLCHAINS/gradle-home"
export ANDROID_USER_HOME="$KLEER_TOOLCHAINS/android-user"
export CARGO_TARGET_DIR="$KLEER_ROOT/vendor/stremio-core-kotlin/target"
export PATH="$JAVA_HOME/bin:$CARGO_HOME/bin:$KLEER_TOOLCHAINS/bin:$PATH"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$KLEER_TOOLCHAINS/bin/aarch64-linux-android28-clang"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$KLEER_TOOLCHAINS/bin/armv7a-linux-androideabi28-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$KLEER_TOOLCHAINS/bin/x86_64-linux-android28-clang"
export CC_aarch64_linux_android="$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
export CC_armv7_linux_androideabi="$CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER"
export CC_x86_64_linux_android="$CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER"
export AR_aarch64_linux_android=/usr/bin/llvm-ar AR_armv7_linux_androideabi=/usr/bin/llvm-ar AR_x86_64_linux_android=/usr/bin/llvm-ar

# Stable development profile: retain upstream Cargo.toml, bound local build memory.
export CARGO_PROFILE_RELEASE_LTO="${CARGO_PROFILE_RELEASE_LTO:-false}"
export CARGO_PROFILE_RELEASE_DEBUG="${CARGO_PROFILE_RELEASE_DEBUG:-0}"
export CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-2}"
