#!/usr/bin/env bash
# usage: shot.sh <name>  -> work/sound/<name>.png (<=1000 px). Screenshot by a file on the phone
# (exec-out is corrupted by a multi-display warning on the Fold).
S=${ADB_SERIAL:-adb-RFGL7221FCD-jeyYxY._adb-tls-connect._tcp}
ROOT=$(cd "$(dirname "$0")/../../.." && pwd)
MSYS_NO_PATHCONV=1 adb -s "$S" shell "screencap -p /sdcard/Download/_akshot.png" 2>/dev/null
MSYS_NO_PATHCONV=1 adb -s "$S" pull /sdcard/Download/_akshot.png "$(cygpath -m "$ROOT/work/sound/$1.full.png")" >/dev/null
"$ROOT/.cache/venv/Scripts/python" -c "
from PIL import Image
im = Image.open(r'$(cygpath -w "$ROOT/work/sound/$1.full.png")'); im.thumbnail((1000, 1000)); im.save(r'$(cygpath -w "$ROOT/work/sound/$1.png")')"
rm -f "$ROOT/work/sound/$1.full.png"
