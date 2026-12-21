#!/usr/bin/env bash
set -euo pipefail
# Independent downloads. Wait for every prerequisite before starting the build.
(
  sudo apt-get update -q
  sudo apt-get install -y -q clang lld llvm
) &
apt_pid=$!
scripts/ci-toolchains.sh "$@" &
sdk_pid=$!
if [[ "${1:-}" == --package ]]; then
  GRADLE_USER_HOME="$PWD/.toolchains/gradle-home" ./gradlew --version
else
  # Fetch locked dependencies while the pinned cross toolchain is being installed.
  CARGO_HOME="$PWD/.toolchains/cargo" cargo +stable fetch --locked \
    --manifest-path vendor/stremio-core-kotlin/Cargo.toml
fi
wait "$apt_pid"
wait "$sdk_pid"
