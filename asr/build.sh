#!/bin/zsh
# 编译话匣子的语音识别库 liblcasr.so。需要 src/：llama.cpp d317870 加上官方改动 34034（nano-support.patch）。用法：build.sh [mac|android]
set -e
cd ${0:A:h}
if [[ $1 == mac ]]; then
  cmake -S app -B build-mac -G Ninja -DCMAKE_BUILD_TYPE=Release -DGGML_CPU_ARM_ARCH=armv8.2-a+fp16+dotprod > build-mac.log
  cmake --build build-mac --target lcasr-test >> build-mac.log
else
  NDK=${ANDROID_NDK:-$HOME/Library/Android/sdk/ndk}
  cmake -S app -B build-android -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=31 -DGGML_CPU_ARM_ARCH=armv8.6-a+fp16+dotprod+i8mm > build-android.log
  cmake --build build-android --target lcasr lcasr-test >> build-android.log
  cp build-android/liblcasr.so ../android/app/src/main/jniLibs/arm64-v8a/
fi
