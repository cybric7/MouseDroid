#!/usr/bin/env bash
# Stage the .NET runtime the on-phone build runs its tools on (il2cpp, later Roslyn and the IL
# patcher) in .cache/mono-runtime. Microsoft's files: not committed.
#
# It is Microsoft's Mono build of .NET for Android, the runtime MAUI apps ship:
#   microsoft.netcore.app.runtime.mono.android-arm64 9.0.16 (nuget.org)
#   sha256 60fb0433157a54c580ca598743110c61a81feea19a29b76f611ed1448acc1100
# SilksongAndroid's Gradle build (`:app:fetchMonoRuntime`) downloads that package, checks the
# hash and lays it out as below; this copies its result (SILKSONG_MONO). It does not download
# anything itself.
#
#   jniLibs/arm64-v8a/*.so   the runtime and its native halves  -> the APK's lib/arm64-v8a
#   bcl/*.dll                the class library                  -> the APK's assets/mono-bcl
#   libs/*.jar               the Java side of .NET's cryptography -> dexed into the APK
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OUT="$ROOT/.cache/mono-runtime"
SRC=${SILKSONG_MONO:-/d/Games/SilksongAndroid/src/SilksongLauncher.Launcher/app/build/mono}
VERSION=9.0.16
SHA=60fb0433157a54c580ca598743110c61a81feea19a29b76f611ed1448acc1100

if [ -f "$OUT/.staged" ] && [ "$(cat "$OUT/.staged")" = "$VERSION" ]; then
    echo "mono runtime $VERSION: already staged in $OUT"; exit 0
fi
NUPKG="$SRC/microsoft.netcore.app.runtime.mono.android-arm64.$VERSION.nupkg"
if [ ! -f "$SRC/jniLibs/arm64-v8a/libmonosgen-2.0.so" ] || [ ! -f "$SRC/assets/mono-bcl/System.Private.CoreLib.dll" ] \
   || ! ls "$SRC"/libs/*.jar >/dev/null 2>&1; then
    echo "no staged Mono runtime at $SRC: build SilksongAndroid's launcher once (its Gradle task" >&2
    echo ":app:fetchMonoRuntime), or set SILKSONG_MONO to a folder with jniLibs/, assets/mono-bcl/, libs/" >&2
    exit 1
fi
# The package the files came out of is still beside them: make sure it is the pinned one.
if [ -f "$NUPKG" ]; then
    GOT=$(sha256sum "$NUPKG" | cut -d' ' -f1)
    [ "$GOT" = "$SHA" ] || { echo "mono runtime: $NUPKG has sha256 $GOT, expected $SHA" >&2; exit 1; }
else
    echo "mono runtime: $NUPKG is not there to check; taking the staged files as they are" >&2
fi

rm -rf "$OUT"; mkdir -p "$OUT/jniLibs/arm64-v8a" "$OUT/bcl" "$OUT/libs"
cp "$SRC"/jniLibs/arm64-v8a/*.so "$OUT/jniLibs/arm64-v8a/"
cp "$SRC"/assets/mono-bcl/* "$OUT/bcl/"
cp "$SRC"/libs/*.jar "$OUT/libs/"
echo "$VERSION" > "$OUT/.staged"
echo "mono runtime $VERSION: $(ls "$OUT/jniLibs/arm64-v8a" | wc -l) native libs, $(ls "$OUT/bcl" | wc -l) class library files, $(ls "$OUT/libs" | wc -l) jar(s) in $OUT"
