#!/usr/bin/env bash
# Code side of the MouseDroid build, on the PC:
#   stage assemblies -> rebuilt packages -> IL patches -> IL2CPP -> libil2cpp.so -> APK
# The data side (data.unity3d, bundles, data.apk) is tools/build_data.sh.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
W="$ROOT/work"; E="$ROOT/.cache/unity-6000.3.13f1"
GAME=/d/SteamLibrary/steamapps/common/MOUSE/MOUSE_Data
export DOTNET_ROOT="$ROOT/.cache/dotnet" DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1
PY="${PY:-python}"
step() { echo "=== $* ($(date +%H:%M:%S))"; }

step "staging assemblies"
rm -rf "$W/asm"; mkdir -p "$W/asm"
BCL="$E/editor/Editor/Data/MonoBleedingEdge/lib/mono/unityaot-linux"
for src in "$BCL" "$BCL/Facades" "$E/android/Variations/il2cpp/Managed" "$GAME/Managed"; do
    for f in "$src"/*.dll; do b=$(basename "$f"); [ -e "$W/asm/$b" ] || cp "$f" "$W/asm/$b"; done
done
# packages rebuilt for Android replace the desktop builds the game shipped
[ -f "$W/packages/Unity.InputSystem.dll" ] || "$PY" "$ROOT/tools/packages/build_inputsystem.py" "$W/packages/Unity.InputSystem.dll"
cp "$W/packages/"*.dll "$W/asm/"

step "patching game code"
"$PY" "$ROOT/tools/compat/build_compat.py" "$W/packages/MouseDroid.Compat.dll" && cp "$W/packages/MouseDroid.Compat.dll" "$W/asm/"
"$PY" "$ROOT/tools/wwise/pinvoke_map.py" "$ROOT/.cache/wwise-unity/Assets/Wwise/API/Runtime/Generated" "$W/ak_pinvoke_map.txt" | head -1
"$PY" "$ROOT/tools/stubs/gen_stubs.py" "$GAME/Managed" "$W/stubs" | tail -1
"$DOTNET_ROOT/dotnet.exe" "$ROOT/tools/patcher/bin/MousePatcher.dll" "$W/asm" "$ROOT/tools/patcher/patches.txt"

step "IL2CPP"
rm -rf "$W/cpp" "$W/data"; mkdir -p "$W/cpp" "$W/data"
{
    echo --convert-to-cpp
    for f in "$W"/asm/*.dll; do echo "--assembly=$(cygpath -w "$f")"; done
    echo "--generatedcppdir=$(cygpath -w "$W/cpp")"
    echo "--data-folder=$(cygpath -w "$W/data")"
    echo --dotnetprofile=unityaot-linux
    echo --emit-null-checks
    echo --enable-array-bounds-check
    echo --static-lib-il2-cpp
} > "$W/il2cpp.rsp"
( cd "$E/editor/Editor/Data/il2cpp/build/deploy" && "$DOTNET_ROOT/dotnet.exe" il2cpp.dll @"$(cygpath -w "$W/il2cpp.rsp")" > "$W/convert.log" 2>&1 ) \
    || { grep -v "^\s*at " "$W/convert.log" | head -20; exit 1; }
echo "  $(ls "$W/cpp" | wc -l) sources, metadata $(stat -c %s "$W/data/Metadata/global-metadata.dat") bytes"

step "native compile"
mkdir -p "$W/native"
"$PY" "$ROOT/tools/il2cpp-build/build.py" "$W/cpp" "$W/native/libil2cpp.so" | tail -3

step "APK"
mkdir -p "$ROOT/build"
bash "$ROOT/tools/apk/build_apk.sh" "$W/native/libil2cpp.so" "$W/stubs" "$ROOT/build/MouseDroid-dev.apk" 2>&1 | grep -v "WARNING\|^Note" | tail -1
step "done"
