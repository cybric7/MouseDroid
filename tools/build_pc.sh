#!/usr/bin/env bash
# The whole MouseDroid build on the PC, from the game folder you name:
#
#   code  game's assemblies -> IL patches -> IL2CPP -> libil2cpp.so -> build/MouseDroid-dev.apk
#   data  data.unity3d -> work/image, the 1,255 Addressables bundles -> work/aa  (Vulkan, Android)
#   then  both -> build/data.apk
#
# Code and data are built at the same time (they only meet in data.apk). Data steps whose
# inputs have not changed since the last run are skipped: the game's files, the converter
# and the data tools are fingerprinted in work/image/.built and work/aa/.built.
#
# usage: tools/build_pc.sh <game folder> [options]
#   <game folder>   the MOUSE folder or its MOUSE_Data folder, Windows or Git Bash form,
#                   e.g. "D:\SteamLibrary\steamapps\common\MOUSE"
#   --install       then put it on the phone: APK, data.apk (changed chunks only), bundles and
#                   sound banks (newer files only). Phone from ADB_SERIAL, or the one connected.
#   --code-only     build the code and the APK, not the data
#   --data-only     build the data, not the code (needs one earlier code build for data.apk)
#   --force-data    rebuild the data even when nothing seems to have changed
#
# Run from Git Bash. Logs: work/logs/code.log, work/logs/data.log.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
W="$ROOT/work"; E="$ROOT/.cache/unity-6000.3.13f1"
LOGS="$W/logs"; PKG=dev.mousedroid; EXT=/sdcard/Android/data/$PKG/files
step() { echo "=== $* ($(date +%H:%M:%S))"; }
die() { echo "error: $*" >&2; exit 1; }

GAME_ARG=""; INSTALL=0; DO_CODE=1; DO_DATA=1; FORCE_DATA=0
for a in "$@"; do
    case "$a" in
        --install) INSTALL=1 ;;
        --code-only) DO_DATA=0 ;;
        --data-only) DO_CODE=0 ;;
        --force-data) FORCE_DATA=1 ;;
        -h|--help) sed -n '2,21p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        -*) die "unknown option $a (see --help)" ;;
        *) [ -z "$GAME_ARG" ] || die "two game folders given: $GAME_ARG, $a"; GAME_ARG=$a ;;
    esac
done
[ -n "$GAME_ARG" ] || die "name the game folder: tools/build_pc.sh \"D:\\SteamLibrary\\steamapps\\common\\MOUSE\" (see --help)"
[ "$DO_CODE$DO_DATA" != 00 ] || die "--code-only and --data-only together leave nothing to do"

# ---- the game folder ---------------------------------------------------------------------
G=$(cygpath -u "$GAME_ARG")
[ -d "$G/MOUSE_Data" ] && G="$G/MOUSE_Data"
[ -d "$G" ] || die "no folder $GAME_ARG"
for f in data.unity3d boot.config ScriptingAssemblies.json RuntimeInitializeOnLoads.json \
         Managed/Assembly-CSharp.dll StreamingAssets/aa/catalog.bin StreamingAssets/aa/StandaloneWindows64; do
    [ -e "$G/$f" ] || die "$G does not look like MOUSE's MOUSE_Data folder: no $f"
done
GAME=$(cd "$G" && pwd)
# This port is made for one engine version; a game update to another one needs a new toolchain.
VER=$(head -c 64 "$GAME/data.unity3d" | tr -c '[:print:]' ' ' | grep -o '[0-9]\{4\}\.[0-9]*\.[0-9]*f[0-9]*' | head -1 || true)
[ "$VER" = 6000.3.13f1 ] || die "the game is built with Unity ${VER:-<unknown>}; this port's toolchain is Unity 6000.3.13f1"
export MOUSE_GAME_DATA=$(cygpath -m "$GAME")   # read by build_game.sh, make_data.py, build_inputsystem.py
echo "game: $MOUSE_GAME_DATA"

# ---- what the build needs on this PC -----------------------------------------------------
PY="$ROOT/.cache/venv/Scripts/python.exe"; export PY
SDK=$(cygpath -u "$LOCALAPPDATA/Android/Sdk")
missing=()
need() { [ -e "$1" ] || missing+=("$2  ($1)"); }
need "$PY" "Python venv with UnityPy, lz4, dnfile, pillow"
need "$ROOT/.cache/dotnet/dotnet.exe" ".NET 8 SDK (portable)"
need "$E/editor/Editor/Data/il2cpp/build/deploy/il2cpp.dll" "Unity 6000.3.13f1 IL2CPP (from the Linux editor)"
need "$E/android/Variations/il2cpp/Release/Libs/arm64-v8a/libunity.so" "Unity 6000.3.13f1 Android player module"
need "$SDK/ndk/27.2.12479018" "Android NDK 27.2.12479018"
need "$SDK/build-tools/36.0.0" "Android SDK build-tools 36.0.0"
need "$SDK/platforms/android-36/android.jar" "Android SDK platform 36"
need "$ROOT/tools/shader-port/native/unityvk.exe" "shader compiler (tools/shader-port/native/build.bat)"
need "$ROOT/tools/patcher/bin/MousePatcher.dll" "IL patcher (dotnet build tools/patcher -o tools/patcher/bin)"
need "$ROOT/.cache/packages/com.unity.inputsystem" "Input System 1.19.0 package source"
ls -d "$HOME"/.cache/silksong/jdk17/*/bin >/dev/null 2>&1 || missing+=("JDK 17  ($HOME/.cache/silksong/jdk17/*/bin)")
[ "$INSTALL" = 0 ] || command -v adb >/dev/null || missing+=("adb on PATH, for --install")
if [ -e "$PY" ] && ! "$PY" -c "import UnityPy, lz4, PIL" 2>/dev/null; then
    missing+=("UnityPy, lz4 and pillow in the venv  ($PY -m pip install UnityPy lz4 pillow dnfile)")
fi
if [ ${#missing[@]} -gt 0 ]; then
    echo "missing on this PC:" >&2; printf '  - %s\n' "${missing[@]}" >&2; exit 1
fi
[ -d "$ROOT/.cache/wwise-unity" ] || [ -f "$W/ak_pinvoke_map.txt" ] \
    || echo "warning: no Wwise integration in .cache/wwise-unity and no work/ak_pinvoke_map.txt: the code build will stop at the sound map" >&2

# Pick the phone now, so a wrong one stops the build before it starts rather than after.
if [ "$INSTALL" = 1 ]; then
    SER=${ADB_SERIAL:-}
    if [ -z "$SER" ]; then
        mapfile -t devs < <(adb devices | tr -d '\r' | awk 'NR > 1 && $2 == "device" { print $1 }')
        [ ${#devs[@]} = 1 ] || die "${#devs[@]} phones connected; name one with ADB_SERIAL=<serial>"
        SER=${devs[0]}
    fi
    adb -s "$SER" get-state >/dev/null 2>&1 || die "phone $SER is not connected"
    echo "phone: $SER"
fi
mkdir -p "$LOGS" "$ROOT/build"

# ---- data (in the background) ------------------------------------------------------------
# A fingerprint of everything that shapes the converted data besides the game's own files.
tools_fp() {
    cat "$ROOT"/tools/data-port/*.py "$ROOT"/tools/shader-port/*.py "$ROOT/tools/shader-port/native/unityvk.exe" \
        $(ls "$ROOT"/tools/shader-port/*.json 2>/dev/null) | sha256sum | cut -c1-16
}
build_data() {
    set -euo pipefail
    local fp img_stamp src dst n_src n_dst
    fp=$(tools_fp)
    mkdir -p "$W/image" "$W/aa/StandaloneWindows64"

    img_stamp="$MOUSE_GAME_DATA $(stat -c '%s %Y' "$GAME/data.unity3d") $fp"
    if [ "$FORCE_DATA" = 0 ] && [ -f "$W/image/data.unity3d" ] && [ "$(cat "$W/image/.built" 2>/dev/null)" = "$img_stamp" ]; then
        step "data.unity3d: up to date, skipped"
    else
        step "data.unity3d: converting"
        rm -f "$W/image/.built"
        "$PY" "$ROOT/tools/data-port/retarget_data.py" "$MOUSE_GAME_DATA/data.unity3d" \
            "$(cygpath -m "$W/image/data.unity3d")" "$(cygpath -m "$ROOT/.cache/shadercache")"
        echo "$img_stamp" > "$W/image/.built"
    fi

    # Bundles: retarget_bundles.py itself skips every bundle whose output is newer than the
    # game's, so a game update redoes only what Steam replaced. What it cannot see is a changed
    # converter: then the bundles that carry shaders are redone (ONLY_SHADER_BUNDLES).
    src="$MOUSE_GAME_DATA/StreamingAssets/aa/StandaloneWindows64"; dst="$(cygpath -m "$W/aa/StandaloneWindows64")"
    # .built: line 1 the game folder, line 2 the tools' fingerprint. It is true of every bundle
    # there is at any moment, so a build that is stopped does not leave the old converter's
    # bundles for the new one's.
    local old_game old_fp have
    old_game=$(sed -n 1p "$W/aa/.built" 2>/dev/null || true); old_fp=$(sed -n 2p "$W/aa/.built" 2>/dev/null || true)
    have=$(find "$W/aa/StandaloneWindows64" -name '*.bundle' -print -quit)
    if [ "$FORCE_DATA" = 1 ] || { [ -n "$old_game" ] && [ "$old_game" != "$MOUSE_GAME_DATA" ]; }; then
        # forced, or another copy of the game: output dates say nothing about it, redo them all
        step "bundles: starting over"
        find "$W/aa/StandaloneWindows64" -name '*.bundle' -delete
    elif [ -n "$have" ] && [ "$old_fp" != "$fp" ]; then
        step "bundles: converter changed, redoing the bundles with shaders"
        ONLY_SHADER_BUNDLES=1 "$PY" "$ROOT/tools/data-port/retarget_bundles.py" "$src" "$dst" "$(cygpath -m "$ROOT/.cache/shadercache")"
    fi
    printf '%s\n%s\n' "$MOUSE_GAME_DATA" "$fp" > "$W/aa/.built"
    n_src=$(find "$GAME/StreamingAssets/aa/StandaloneWindows64" -name '*.bundle' | wc -l)
    step "bundles: converting what is new or changed ($n_src in the game)"
    "$PY" "$ROOT/tools/data-port/retarget_bundles.py" "$src" "$dst" "$(cygpath -m "$ROOT/.cache/shadercache")"
    n_dst=$(find "$W/aa/StandaloneWindows64" -name '*.bundle' | wc -l)
    [ "$n_dst" -ge "$n_src" ] || { echo "only $n_dst of $n_src bundles were written" >&2; exit 1; }
    step "data done"
}

T0=$(date +%s)
DATA_PID=""
if [ "$DO_DATA" = 1 ]; then
    step "data: started in the background (log: work/logs/data.log)"
    ( build_data ) > "$LOGS/data.log" 2>&1 &
    DATA_PID=$!
fi
# If the code build fails (or Ctrl+C), do not leave the data build running on its own: stop
# the background shell and the programs under it (Git Bash's ps lists PID and PPID first).
kill_tree() {
    local kid
    for kid in $(ps | awk -v p="$1" '$2 == p { print $1 }'); do kill_tree "$kid"; done
    kill "$1" 2>/dev/null || true
}
trap '[ -z "$DATA_PID" ] || kill_tree "$DATA_PID"' EXIT

# ---- code (in the foreground) ------------------------------------------------------------
if [ "$DO_CODE" = 1 ]; then
    step "code: building (log: work/logs/code.log)"
    if ! bash "$ROOT/tools/build_game.sh" > "$LOGS/code.log" 2>&1; then
        tail -25 "$LOGS/code.log" >&2; die "code build failed (work/logs/code.log)"
    fi
    grep '^===\|sources, metadata\|translation units\|MouseDroid-dev.apk' "$LOGS/code.log" | sed 's/^/  /' || true
fi

if [ -n "$DATA_PID" ]; then
    if ! wait "$DATA_PID"; then
        DATA_PID=""; tail -25 "$LOGS/data.log" >&2; die "data build failed (work/logs/data.log)"
    fi
    DATA_PID=""
    grep '^===\|GB\|bundles,\|done in\|FAILED' "$LOGS/data.log" | sed 's/^/  /' || true
fi
trap - EXIT

# ---- data.apk ----------------------------------------------------------------------------
[ -f "$W/data/Metadata/global-metadata.dat" ] || die "no code build yet (work/data/Metadata): run once without --data-only"
[ -f "$W/image/data.unity3d" ] || die "no converted data yet (work/image): run once without --code-only"
step "data.apk"
"$PY" "$ROOT/tools/apk/make_data.py" "$(cygpath -m "$ROOT/build/data.apk")" | tail -1
echo "built in $(( ($(date +%s) - T0) / 60 )) min $(( ($(date +%s) - T0) % 60 )) s:"
ls -la "$ROOT/build/MouseDroid-dev.apk" "$ROOT/build/data.apk" 2>/dev/null | awk '{ printf "  %6.0f MB  %s\n", $5 / 1e6, $NF }'

# ---- onto the phone ----------------------------------------------------------------------
if [ "$INSTALL" = 1 ]; then
    export MSYS_NO_PATHCONV=1
    a() { adb -s "$SER" "$@"; }
    step "phone: installing the APK"
    a shell am force-stop $PKG
    a install -r "$(cygpath -m "$ROOT/build/MouseDroid-dev.apk")" | tail -1
    a shell mkdir -p $EXT/aa
    step "phone: data.apk (changed chunks only)"
    "$PY" "$(cygpath -m "$ROOT/tools/apk/push_delta.py")" "$(cygpath -m "$ROOT/build/data.apk")" $EXT/data.apk "$SER"
    step "phone: bundles (newer files only)"
    a push --sync "$(cygpath -m "$W/aa/StandaloneWindows64")" $EXT/aa/ | tail -1
    step "phone: sound banks (newer files only)"
    a push --sync "$MOUSE_GAME_DATA/StreamingAssets/Audio" $EXT/ | tail -1
    # adb makes folders shell:ext_data_rw 2770, which the game's own process cannot enter
    a shell "chmod 777 $EXT $EXT/aa $EXT/aa/StandaloneWindows64; find $EXT/Audio -type d -exec chmod 777 {} +; true"
    step "phone: ready (start MOUSE from the launcher)"
fi
