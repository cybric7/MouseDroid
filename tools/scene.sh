#!/usr/bin/env bash
# usage: scene.sh "<radius> [name fragment]" | "ui [name fragment]" [out name]
# Lists renderers near the camera (or UI graphics) with their materials (tools/compat/Scene.cs)
# into work/<out>.txt.
export MSYS_NO_PATHCONV=1
ROOT=$(cd "$(dirname "$0")/.." && pwd); D=${ADB_SERIAL:-10.100.102.14:35615}
F=/sdcard/Android/data/dev.mousedroid/files; OUT=${2:-scene}
adb -s "$D" shell "rm -f $F/dump/scene.txt; echo '$1' > $F/scene.tmp; chmod 666 $F/scene.tmp; mv $F/scene.tmp $F/scene"
for i in $(seq 1 10); do
    sleep 1
    if adb -s "$D" shell "ls $F/dump/scene.txt" >/dev/null 2>&1; then
        adb -s "$D" exec-out "cat $F/dump/scene.txt" > "$ROOT/work/$OUT.txt"; echo "report: work/$OUT.txt ($(wc -l < "$ROOT/work/$OUT.txt") lines)"; exit 0
    fi
done
echo "no answer"; exit 1
