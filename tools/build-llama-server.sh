#!/usr/bin/env bash
# Eiko-Dive 3.5 — بناء llama-server لأندرويد arm64 للتضمين في APK.
# المتطلبات: Android NDK + CMake + Git. الناتج:
#   android-app/app/src/main/jniLibs/arm64-v8a/libllama-server.so
# ثم: cd android-app && ./gradlew assembleDebug
set -euo pipefail
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-$HOME/Android/Sdk/ndk/26.1.10909125}}"
API=30
OUT="$(cd "$(dirname "$0")/.." && pwd)/android-app/app/src/main/jniLibs/arm64-v8a"
BUILD=/tmp/llama-build-android
SRC=/tmp/llama.cpp
[ -d "$NDK" ] || { echo "NDK غير موجود: $NDK"; exit 1; }
mkdir -p "$OUT"; rm -rf "$BUILD"; mkdir -p "$BUILD"
[ -d "$SRC" ] || git clone --depth 1 https://github.com/ggml-org/llama.cpp "$SRC"
cmake -S "$SRC" -B "$BUILD" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-$API \
  -DANDROID_STL=c++_static -DLLAMA_NATIVE=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_CURL=OFF \
  -DGGML_OPENMP=OFF -DCMAKE_BUILD_TYPE=Release
cmake --build "$BUILD" --target llama-server -j"$(nproc)"
cp "$BUILD/bin/llama-server" "$OUT/libllama-server.so"
echo "تم: $OUT/libllama-server.so ($(du -h "$OUT/libllama-server.so" | cut -f1))"
