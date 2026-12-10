#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Build and run the shared-destination vm_copy regression on Android.
set -e
cd "$(dirname "$0")/.."
NDK="${ANDROID_NDK:-$HOME/dev/env/android-sdk/ndk/29.0.14206865}"
cmake -S . -B build/android -G Ninja -DCMAKE_BUILD_TYPE=RelWithDebInfo \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-33 -DIDROID_BUILD_HOST_TESTS=ON
cmake --build build/android --target vmcopytest
adb -s "${ANDROID_SERIAL:-emulator-5554}" push build/android/vmcopytest /data/local/tmp/idroid-vmcopytest
adb -s "${ANDROID_SERIAL:-emulator-5554}" shell chmod 755 /data/local/tmp/idroid-vmcopytest
adb -s "${ANDROID_SERIAL:-emulator-5554}" shell /data/local/tmp/idroid-vmcopytest
