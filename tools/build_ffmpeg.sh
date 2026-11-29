#!/bin/bash
# Builds the small FFmpeg used here: audio decoders + PGS subtitles, nothing else.
#   FFMPEG_SRC=/path/to/ffmpeg ANDROID_NDK=/path/to/ndk tools/build_ffmpeg.sh android
#   FFMPEG_SRC=/path/to/ffmpeg tools/build_ffmpeg.sh host        (for the Linux test tools)
set -e
: "${FFMPEG_SRC:?set FFMPEG_SRC to an FFmpeg 8.0 checkout}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
COMMON="--disable-everything --disable-programs --disable-doc --disable-avdevice --disable-avfilter --disable-swscale --disable-avformat --disable-network --disable-autodetect --enable-avcodec --enable-swresample --enable-avutil \
 --enable-decoder=ac3,eac3,dca,truehd,mlp,pcm_bluray,pgssub --enable-parser=ac3,dca,mlp --enable-static --disable-shared --enable-pic --disable-debug --enable-small"
B="$ROOT/build/ffmpeg-$1"; mkdir -p "$B"; cd "$B"
if [ "$1" = android ]; then
  : "${ANDROID_NDK:?set ANDROID_NDK}"
  TC=$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64
  OUT="$ROOT/third_party/ffmpeg/android-arm64"
  "$FFMPEG_SRC/configure" $COMMON --prefix="$OUT" --target-os=android --arch=aarch64 --enable-cross-compile \
   --cc=$TC/bin/aarch64-linux-android29-clang --cxx=$TC/bin/aarch64-linux-android29-clang++ --ar=$TC/bin/llvm-ar --nm=$TC/bin/llvm-nm --ranlib=$TC/bin/llvm-ranlib --strip=$TC/bin/llvm-strip --sysroot=$TC/sysroot
else
  OUT="$ROOT/third_party/ffmpeg/host"
  "$FFMPEG_SRC/configure" $COMMON --prefix="$OUT" --disable-x86asm
fi
make -j"$(nproc)" && make install
