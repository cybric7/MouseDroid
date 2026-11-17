#!/usr/bin/env bash
# usage: probe.sh "<shader name fragments>" [out name]
# Runs the in-game material probe (tools/compat/Probe.cs) and pulls its report to
# work/<out>.txt plus any dumped textures to work/dump/. Restarts the game when it
# is not running or does not answer (the first launch after an install can hang).
export MSYS_NO_PATHCONV=1
ROOT=$(cd "$(dirname "$0")/.." && pwd); D=${ADB_SERIAL:-10.100.102.14:35615}
F=/sdcard/Android/data/dev.mousedroid/files; OUT=${2:-probe}
a() { adb -s "$D" shell "$@"; }
start() { a "am force-stop dev.mousedroid; am start -n dev.mousedroid/dev.mousedroid.shell.MouseActivity >/dev/null"; sleep ${BOOT_WAIT:-45}; }
ask() {
    a "rm -f $F/dump/probe.txt; echo '$1' > $F/probe.tmp; chmod 666 $F/probe.tmp; mv $F/probe.tmp $F/probe"
    for i in $(seq 1 15); do sleep 2; a "ls $F/dump/probe.txt" >/dev/null 2>&1 && return 0; done
    return 1
}
a "input keyevent KEYCODE_WAKEUP"
[ -n "$(a pidof dev.mousedroid | tr -d '\r')" ] || start
ask "$1" || { echo "no answer, restarting"; start; ask "$1" || { echo "probe did not answer"; exit 1; }; }
mkdir -p "$ROOT/work/dump"
adb -s "$D" pull "$F/dump/." "$(cygpath -w "$ROOT/work/dump")" >/dev/null
cp "$ROOT/work/dump/probe.txt" "$ROOT/work/$OUT.txt"; echo "report: work/$OUT.txt"
