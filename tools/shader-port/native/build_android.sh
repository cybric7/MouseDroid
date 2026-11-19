#!/usr/bin/env bash
# The shader converter's native half for the phone (android-arm64), cross-compiled on this PC:
#
#   libunityvk.so    unityvk.cpp (HLSLcc + glslang) as a position-independent EXECUTABLE. The name is
#                    what makes Android unpack it from the APK into the app's library folder, the one
#                    place besides app storage a program may be run from.
#   libmouselz4.so   LZ4 1.9.4 as a shared library: the phone's Python has no lz4 module, and
#                    tools/ondevice/pyshim/lz4 calls this instead. 1.9.4 is the version inside the
#                    PC's python-lz4, so high-compression output is the same on both.
#
# Sources: _ref/native/HLSLcc and _ref/native/glslang (the checkouts the Windows unityvk.exe was built
# from, see _ref/native/build.bat), lz4 cloned at the tag below into .cache/src/lz4.
#
# usage: build_android.sh <out dir>       (build_apk.sh runs it; the build tree is cached in .cache)
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../.." && pwd)
OUT=$1
LZ4_REPO=https://github.com/lz4/lz4.git
LZ4_TAG=v1.9.4
LZ4_COMMIT=5ff839680134437dbf4678f3d0c7b371d84f4964

SDK=$(cygpath -m "$LOCALAPPDATA/Android/Sdk")
NDK="$SDK/ndk/27.2.12479018"
NDK_BIN="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"
CMAKE_BIN="$SDK/cmake/3.22.1/bin"
REF=$(cygpath -m "$ROOT/_ref/native")
B=$(cygpath -m "$ROOT/.cache/unityvk-android")
mkdir -p "$OUT" "$B"

cm() { PATH="$(cygpath -u "$CMAKE_BIN"):$PATH" cmake "$@"; }
configure() {   # <source> <build dir> [extra cmake args]
    local src=$1 bld=$2; shift 2
    cm -S "$src" -B "$bld" -G Ninja -DCMAKE_MAKE_PROGRAM="$CMAKE_BIN/ninja.exe" \
        -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a \
        -DANDROID_PLATFORM=android-24 -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_INSTALL_PREFIX="$B/out" "$@"
}

if [ ! -f "$B/out/lib/libglslang.a" ]; then
    echo "building glslang for android-arm64 (once; a few minutes)"
    configure "$REF/glslang" "$B/glslang" -DENABLE_OPT=OFF -DGLSLANG_TESTS=OFF -DENABLE_GLSLANG_BINARIES=OFF \
        -DBUILD_SHARED_LIBS=OFF > "$B/glslang.log" 2>&1 || { tail -30 "$B/glslang.log" >&2; exit 1; }
    cm --build "$B/glslang" --target install >> "$B/glslang.log" 2>&1 || { grep -E "error|FAILED" "$B/glslang.log" | tail -40 >&2; exit 1; }
fi
if [ ! -f "$B/out/lib/libhlslcc.a" ]; then
    echo "building HLSLcc for android-arm64"
    configure "$REF/HLSLcc" "$B/hlslcc" -DHLSLCC_LIBRARY_SHARED=OFF > "$B/hlslcc.log" 2>&1 || { tail -30 "$B/hlslcc.log" >&2; exit 1; }
    cm --build "$B/hlslcc" --target install >> "$B/hlslcc.log" 2>&1 || { grep -E "error|FAILED" "$B/hlslcc.log" | tail -40 >&2; exit 1; }
fi

LIBS=""
for l in hlslcc glslang SPIRV MachineIndependent GenericCodeGen OSDependent glslang-default-resource-limits; do
    [ -f "$B/out/lib/lib$l.a" ] && LIBS="$LIBS -l$l"
done
"$NDK_BIN/clang++.exe" --target=aarch64-linux-android24 -std=c++17 -O2 -DNDEBUG -fPIE -pie -static-libstdc++ \
    -Wl,-z,max-page-size=16384 -Wl,--gc-sections -ffunction-sections -fdata-sections \
    -I"$B/out/include" -I"$B/out/include/hlslcc" -I"$REF/HLSLcc/include" \
    -o "$B/unityvk" "$(cygpath -m "$HERE/unityvk.cpp")" -L"$B/out/lib" -Wl,--start-group $LIBS -Wl,--end-group
"$NDK_BIN/llvm-strip.exe" -o "$(cygpath -m "$OUT/libunityvk.so")" "$B/unityvk"

LZ4="$ROOT/.cache/src/lz4"
if [ ! -d "$LZ4/.git" ]; then
    mkdir -p "$(dirname "$LZ4")"
    git clone -q --depth 1 --branch "$LZ4_TAG" "$LZ4_REPO" "$LZ4" || { echo "cannot clone $LZ4_REPO" >&2; exit 1; }
fi
[ "$(git -C "$LZ4" rev-parse HEAD)" = "$LZ4_COMMIT" ] || { echo "$LZ4 is not lz4 $LZ4_TAG ($LZ4_COMMIT)" >&2; exit 1; }
L=$(cygpath -m "$LZ4")
"$NDK_BIN/clang.exe" --target=aarch64-linux-android24 -shared -fPIC -O3 -DNDEBUG -fvisibility=default \
    -Wl,-z,max-page-size=16384 -Wl,-soname,libmouselz4.so \
    -o "$B/libmouselz4.so" "$L/lib/lz4.c" "$L/lib/lz4hc.c"
"$NDK_BIN/llvm-strip.exe" --strip-unneeded -o "$(cygpath -m "$OUT/libmouselz4.so")" "$B/libmouselz4.so"

# the licences that have to travel with the binaries
mkdir -p "$OUT/licenses"
cp "$REF/HLSLcc/license.txt" "$OUT/licenses/HLSLcc.txt"
cp "$REF/glslang/LICENSE.txt" "$OUT/licenses/glslang.txt"
cp "$LZ4/lib/LICENSE" "$OUT/licenses/lz4.txt"
ls -l "$OUT"
