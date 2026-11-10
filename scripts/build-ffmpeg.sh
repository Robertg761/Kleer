#!/usr/bin/env bash
# Builds libffmpegJNI.so (Media3 1.5.1's FFmpeg audio extension) for every supported ABI from pinned
# sources: FFmpeg n6.0.1 fetched by commit and checked, and the vendored JNI glue in
# vendor/media3-decoder-ffmpeg. Audio decoders only, LGPL configuration (no --enable-gpl/nonfree).
# FFmpeg is configured once per ABI and cached under .toolchains/ffmpeg; the JNI library is relinked
# on every run with the project's 16 KiB page-size and RELRO flags.
set -euo pipefail
source "$(dirname "$0")/android-env.sh"

FFMPEG_REPOSITORY=https://github.com/FFmpeg/FFmpeg
FFMPEG_TAG=n6.0.1
FFMPEG_COMMIT=c41ff724ede7da657762d61097e26fac296c53bf
# Codecs devices often lack (DTS, TrueHD, AC-3/E-AC-3 on phones and some TVs) plus a few lossless and
# legacy formats. AAC, MP3 and video always use the platform's decoders.
DECODERS=(ac3 eac3 dca truehd mlp flac alac vorbis opus pcm_mulaw pcm_alaw)
ABIS="${KLEER_ABIS:-arm64-v8a,armeabi-v7a,x86_64}"

vendor="$KLEER_ROOT/vendor/media3-decoder-ffmpeg"
work="$KLEER_TOOLCHAINS/ffmpeg"
src="$work/src-$FFMPEG_COMMIT"
jobs="$(nproc 2>/dev/null || echo 2)"

tool() { # Prefer the host's LLVM tools (see android-env.sh); fall back to the NDK's on x86_64 hosts.
  if [[ -x "/usr/bin/$1" ]]; then echo "/usr/bin/$1"; else echo "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/$1"; fi
}
compiler() { # The workspace wrapper (host Clang) when bootstrapped, otherwise the NDK's own Clang.
  if [[ -x "$KLEER_TOOLCHAINS/bin/$1" ]]; then echo "$KLEER_TOOLCHAINS/bin/$1"
  else echo "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/$1"; fi
}

if [[ ! -f "$src/.kleer-verified" ]]; then
  rm -rf "$src.tmp"
  mkdir -p "$src.tmp"
  git -C "$src.tmp" init -q
  git -C "$src.tmp" fetch -q --depth 1 "$FFMPEG_REPOSITORY" "refs/tags/$FFMPEG_TAG"
  git -C "$src.tmp" -c advice.detachedHead=false checkout -q FETCH_HEAD
  actual="$(git -C "$src.tmp" rev-parse HEAD)"
  if [[ "$actual" != "$FFMPEG_COMMIT" ]]; then
    echo "FFmpeg $FFMPEG_TAG resolved to $actual, expected $FFMPEG_COMMIT" >&2
    exit 1
  fi
  touch "$src.tmp/.kleer-verified"
  rm -rf "$src"
  mv "$src.tmp" "$src"
fi

common=(
  --target-os=android --enable-cross-compile --pkg-config=false
  --enable-static --disable-shared --enable-pic --disable-debug --disable-doc --disable-programs
  --disable-autodetect --disable-everything --disable-avdevice --disable-avformat --disable-swscale
  --disable-postproc --disable-avfilter --disable-network --disable-symver --enable-swresample
  --disable-v4l2-m2m --disable-vulkan
)
for decoder in "${DECODERS[@]}"; do common+=("--enable-decoder=$decoder"); done

IFS=, read -ra abi_list <<< "$ABIS"
for abi in "${abi_list[@]}"; do
  case "$abi" in
    arm64-v8a) target=aarch64-linux-android28; arch=(--arch=aarch64 --cpu=armv8-a) ;;
    armeabi-v7a) target=armv7a-linux-androideabi28; arch=(--arch=arm --cpu=armv7-a --extra-cflags=-mfloat-abi=softfp) ;;
    # Media3's own build disables x86 assembly (it needs NASM); the emulator ABI only has to work.
    x86_64) target=x86_64-linux-android28; arch=(--arch=x86_64 --cpu=x86-64 --disable-asm) ;;
    *) echo "Unsupported ABI $abi" >&2; exit 2 ;;
  esac
  cc="$(compiler "$target-clang")"
  configuration=("${arch[@]}" "${common[@]}" "--cc=$cc" "--nm=$(tool llvm-nm)" "--ar=$(tool llvm-ar)"
    "--ranlib=$(tool llvm-ranlib)" "--strip=$(tool llvm-strip)")
  stamp="$(printf '%s\n' "$FFMPEG_COMMIT" "${configuration[@]}" | sha256sum | cut -c1-16)"
  build="$work/build-$abi-$stamp"
  if [[ ! -f "$build/.kleer-installed" ]]; then
    rm -rf "$build"
    mkdir -p "$build/obj"
    (cd "$build/obj" && "$src/configure" --prefix="$build/install" "${configuration[@]}" > "$build/configure.log" 2>&1) || {
      tail -n 40 "$build/obj/ffbuild/config.log" >&2 || true
      exit 1
    }
    make -C "$build/obj" -j"$jobs" > "$build/make.log" 2>&1 || { tail -n 40 "$build/make.log" >&2; exit 1; }
    make -C "$build/obj" install-libs install-headers > /dev/null
    touch "$build/.kleer-installed"
  fi

  output="$KLEER_ROOT/playback/build/generated/ffmpegJniLibs/$abi"
  mkdir -p "$output"
  # The glue is plain C apart from extern "C"; no C++ runtime is linked (--no-undefined proves it).
  "$cc" -x c++ -std=c++11 -fno-exceptions -fno-rtti "$vendor/jni/ffmpeg_jni.cc" \
    -I"$build/install/include" -O2 -fPIC -fvisibility=hidden -Wall -Wno-unused-variable -shared \
    -L"$build/install/lib" -lswresample -lavcodec -lavutil -lm -llog \
    -Wl,--no-undefined -Wl,--exclude-libs,ALL -Wl,-Bsymbolic -Wl,--build-id=sha1 -Wl,-soname,libffmpegJNI.so \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    -Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack \
    -o "$output/libffmpegJNI.so.tmp"
  "$(tool llvm-strip)" --strip-unneeded "$output/libffmpegJNI.so.tmp"
  mv "$output/libffmpegJNI.so.tmp" "$output/libffmpegJNI.so"
done
