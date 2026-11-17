#!/usr/bin/env bash
# Push the bundles retarget_bundles.py rewrote (work/aa/StandaloneWindows64/changed.txt) to the phone.
set -euo pipefail
export MSYS_NO_PATHCONV=1
ROOT=$(cd "$(dirname "$0")/.." && pwd); R=$(cygpath -m "$ROOT")
D=${ADB_SERIAL:-10.100.102.14:35615}; DST=/sdcard/Android/data/dev.mousedroid/files/aa/StandaloneWindows64
SRC="$R/work/aa/StandaloneWindows64"
mapfile -t files < <(tr -d '\r' < "$SRC/changed.txt" | sed '/^$/d')
echo "${#files[@]} bundles"
for ((i = 0; i < ${#files[@]}; i += 40)); do
    args=(); for f in "${files[@]:i:40}"; do args+=("$SRC/$f"); done
    adb -s "$D" push "${args[@]}" "$DST/" | tail -1
done
adb -s "$D" shell "chmod 777 ${DST%/*} $DST; chmod 666 $DST/* 2>/dev/null; true"
