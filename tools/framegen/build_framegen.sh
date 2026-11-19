#!/usr/bin/env bash
# Lossless Scaling frame generation, the native side: two libraries for the shell APK.
#
#   libbloodframe.so  the engine: Bloodframe (https://github.com/ducvd89/bloodframe, MIT; lsfg-vk 1.0
#                     by PancakeTAS via GameNative's Android fork), built at the commit
#                     D:\Games\Bloodborne-Android pins. Its C API is bb_lsfg.h (the copy here is
#                     checked against the commit's).
#   libmousefg.so     this port's side of it: mousefg.cpp (gets between Unity and Vulkan).
#
# Lossless Scaling's shaders are NOT built or shipped: the engine reads them at run time from the
# Lossless.dll the player chooses in the launcher.
#
# usage: build_framegen.sh <out dir>      (build_apk.sh runs it; results are cached in .cache)
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=$1
BLOODFRAME_REPO=https://github.com/ducvd89/bloodframe.git
BLOODFRAME_COMMIT=50d1e312f8af62f787b138ca8ff398b07d6245a1

SDK=$(cygpath -m "$LOCALAPPDATA/Android/Sdk")
NDK="$SDK/ndk/27.2.12479018"
NDK_BIN="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"
CMAKE_BIN="$SDK/cmake/3.22.1/bin"
SRC="$ROOT/.cache/src/bloodframe"
BUILD="$ROOT/.cache/bloodframe-build"
mkdir -p "$OUT"

# ---- the engine ----
if [ ! -d "$SRC/.git" ]; then
    mkdir -p "$(dirname "$SRC")"
    git clone -q "$BLOODFRAME_REPO" "$SRC" || { echo "cannot clone $BLOODFRAME_REPO" >&2; exit 1; }
fi
if [ "$(git -C "$SRC" rev-parse HEAD)" != "$BLOODFRAME_COMMIT" ]; then
    git -C "$SRC" cat-file -e "$BLOODFRAME_COMMIT^{commit}" 2>/dev/null || git -C "$SRC" fetch -q origin
    git -C "$SRC" -c advice.detachedHead=false checkout -q "$BLOODFRAME_COMMIT"
    rm -rf "$BUILD"
fi
git -C "$SRC" submodule update -q --init -- thirdparty/pe-parse thirdparty/volk
cmp -s "$SRC/android/bb_lsfg.h" "$HERE/bb_lsfg.h" ||
    { echo "tools/framegen/bb_lsfg.h differs from the pinned commit's android/bb_lsfg.h" >&2; exit 1; }
if [ ! -f "$BUILD/android/libbloodframe.so" ]; then
    echo "building libbloodframe.so (once; a few minutes)"
    rm -rf "$BUILD"
    PATH="$(cygpath -u "$CMAKE_BIN"):$PATH" cmake -S "$(cygpath -m "$SRC")" -B "$(cygpath -m "$BUILD")" -G Ninja \
        -DBLOODFRAME=ON -DCMAKE_MAKE_PROGRAM="$CMAKE_BIN/ninja.exe" \
        -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a \
        -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" > "$BUILD.log" 2>&1 ||
        { tail -30 "$BUILD.log" >&2; rm -rf "$BUILD"; exit 1; }
    PATH="$(cygpath -u "$CMAKE_BIN"):$PATH" cmake --build "$(cygpath -m "$BUILD")" --target bloodframe >> "$BUILD.log" 2>&1 ||
        { grep -E "error|FAILED" "$BUILD.log" | tail -40 >&2; exit 1; }
fi
"$NDK_BIN/llvm-strip.exe" --strip-debug -o "$(cygpath -m "$OUT/libbloodframe.so")" "$(cygpath -m "$BUILD/android/libbloodframe.so")"

# ---- this port's side ----
"$NDK_BIN/clang++.exe" --target=aarch64-linux-android29 -std=c++20 -shared -fPIC -O2 -fno-exceptions -fno-rtti \
    -fvisibility=hidden -static-libstdc++ -Wall -Wextra -Wno-unused-parameter -Wno-missing-field-initializers -Wl,-z,max-page-size=16384 \
    -I"$(cygpath -m "$HERE")" -o "$(cygpath -m "$OUT/libmousefg.so")" "$(cygpath -m "$HERE/mousefg.cpp")" \
    -llog -lnativewindow -ldl
ls -la "$OUT/libbloodframe.so" "$OUT/libmousefg.so"
