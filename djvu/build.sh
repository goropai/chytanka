#!/bin/sh
# Збирає app/src/main/jniLibs/<abi>/libchytanka_djvu.so. Потрібно лише після змін у цій теці.
#   NDK=/шлях/до/ndk sh djvu/build.sh [додаткові архітектури, наприклад x86_64]
# Вистачає частини NDK r28c: clang, ld.lld, sysroot для API 26 і lib/clang.
set -e
cd "$(dirname "$0")"
BIN=$(ls -d "${NDK:?Вкажіть NDK}"/toolchains/llvm/prebuilt/*/bin | head -1)
for abi in arm64-v8a armeabi-v7a "$@"; do
  case $abi in arm64-v8a) t=aarch64-linux-android26;; armeabi-v7a) t=armv7a-linux-androideabi26;; x86_64) t=x86_64-linux-android26;; esac
  out=../app/src/main/jniLibs/$abi; [ "$abi" = x86_64 ] && out=${X86_OUT:-build/x86_64}; mkdir -p "$out"
  "$BIN/clang" --target=$t --sysroot="$BIN/../sysroot" -O2 -fPIC -shared -fvisibility=hidden -fstack-protector-strong -D_FORTIFY_SOURCE=2 -Wall \
    -Wl,-soname,libchytanka_djvu.so -Wl,-z,max-page-size=16384 -Wl,-z,relro,-z,now -Wl,--gc-sections -Wl,--build-id=none -s \
    jni.c djvu.c -ljnigraphics -lm -o "$out/libchytanka_djvu.so"
  ls -l "$out/libchytanka_djvu.so"
done
