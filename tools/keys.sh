#!/usr/bin/env bash
# usage: keys.sh <KEYCODE|sleep:N> ...   Sends key events to the game, and only to the game:
# stops as soon as another window has focus, so input never lands in whatever the user has open.
export MSYS_NO_PATHCONV=1
D=${ADB_SERIAL:-10.100.102.14:35615}
for k in "$@"; do
    case $k in sleep:*) sleep "${k#sleep:}"; continue;; esac
    f=$(adb -s "$D" shell "dumpsys window | grep mCurrentFocus | tail -1" | tr -d '\r')
    case $f in *dev.mousedroid*MouseActivity*) ;; *) echo "game not focused ($f); not sending $k" >&2; exit 1;; esac
    adb -s "$D" shell "input keyevent KEYCODE_$k"
done
