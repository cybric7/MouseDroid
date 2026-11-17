#!/usr/bin/env bash
# Package, install, launch, and collect what happened.
#   data.apk (make_data.py) -> install APK -> delta-push data -> launch -> log + screenshot
# usage: deploy.sh [seconds to wait, default 45]
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
R=$(cygpath -m "$ROOT")   # the same, for Windows programs
WAIT=${1:-45}
D=${ADB_SERIAL:-10.100.102.14:35615}
PKG=dev.mousedroid
EXT=/sdcard/Android/data/$PKG/files
PY=${PY:-"$R/.cache/venv/Scripts/python"}
a() { MSYS_NO_PATHCONV=1 adb -s "$D" shell "$@"; }
export MSYS_NO_PATHCONV=1

"$PY" "$R/tools/apk/make_data.py" "$R/build/data.apk" | tail -1
a am force-stop $PKG
adb -s "$D" install -r "$R/build/MouseDroid-dev.apk" | tail -1
python "$R/tools/apk/push_delta.py" "$R/build/data.apk" "$EXT/data.apk" "$D"
# adb creates folders as shell:ext_data_rw 2770, which the game cannot traverse
a "chmod 777 $EXT/aa $EXT/aa/StandaloneWindows64 2>/dev/null; true"
a input keyevent KEYCODE_WAKEUP
a logcat -c
a am start -n $PKG/dev.mousedroid.shell.MouseActivity >/dev/null
sleep "$WAIT"
P=$(a pidof $PKG | tr -d '\r' || true)
N=$( (ls "$ROOT"/work/run-*.log 2>/dev/null || true) | wc -l); LOG="$ROOT/work/run-$((N + 1)).log"
adb -s "$D" logcat -d -v brief > "$LOG"
echo "pid ${P:-<dead>}; log $LOG"
grep -E "^[EWF]/(Unity|IL2CPP|DEBUG|AndroidRuntime|libc)" "$LOG" | sed 's/^\([EWF]\)\/[A-Za-z0-9]* *([ 0-9]*): /\1 /' \
    | grep -v -E "^. +(at |UnityEngine\.|System\.|---)|^. *$|^. [A-Za-z0-9_.\`<>|]+[:.][A-Za-z0-9_<>\`|.]+\(.*\)$" \
    | sort | uniq -c | sort -rn | head -40
DISP=$(a "dumpsys SurfaceFlinger --display-id" | head -1 | sed 's/^Display \([0-9]*\).*/\1/' | tr -d '\r')
adb -s "$D" exec-out screencap -d "$DISP" -p > "$ROOT/work/shot.png"
"$PY" -c "
from PIL import Image
im = Image.open(r'$(cygpath -w "$ROOT/work/shot.png")'); im.thumbnail((900, 900)); im.save(r'$(cygpath -w "$ROOT/work/shot_s.png")')" 2>/dev/null || true
