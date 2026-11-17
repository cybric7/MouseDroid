#!/usr/bin/env bash
# usage: shot.sh <name>  -> work/<name>.png (full) and work/<name>_s.png (<=900 px)
export MSYS_NO_PATHCONV=1
ROOT=$(cd "$(dirname "$0")/.." && pwd); D=${ADB_SERIAL:-10.100.102.14:35615}
DISP=$(adb -s "$D" shell "dumpsys SurfaceFlinger --display-id" | head -1 | sed 's/^Display \([0-9]*\).*/\1/' | tr -d '\r')
adb -s "$D" exec-out screencap -d "$DISP" -p > "$ROOT/work/$1.png"
"$ROOT/.cache/venv/Scripts/python" -c "
from PIL import Image
im = Image.open(r'$(cygpath -w "$ROOT/work/$1.png")'); im.thumbnail((900, 900)); im.save(r'$(cygpath -w "$ROOT/work/$1_s.png")')"
