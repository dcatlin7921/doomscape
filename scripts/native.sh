#!/usr/bin/env bash
# Build only the native runtime. No game data is needed.
set -euo pipefail
cd -P "$(dirname "$0")/.."
: "${ANDROID_NDK_HOME:?Point ANDROID_NDK_HOME at Android NDK r27b}"
test -f "$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" || { echo "NDK toolchain missing" >&2; exit 1; }
if (( $# == 0 )); then set -- x86_64 arm64-v8a; fi
python3 runtime/prepare.py
for abi in "$@"; do
    case "$abi" in x86_64|arm64-v8a) ;; *) echo "Unsupported ABI $abi" >&2; exit 2 ;; esac
    cmake -S native -B "build/$abi" \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-21 \
        -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON
    cmake --build "build/$abi" --target doomscape --parallel "${JOBS:-4}"
done
