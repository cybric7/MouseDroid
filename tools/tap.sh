#!/usr/bin/env bash
# usage: tap.sh <x> <y> [hold ms, default 300]   Touches the game, and only the game:
# refuses when another window has focus, so a tap never lands in whatever the user has open.
# (A plain `input tap` is shorter than a game frame; the hold makes the press register.)
export MSYS_NO_PATHCONV=1
D=${ADB_SERIAL:-10.100.102.14:35615}
f=$(adb -s "$D" shell "dumpsys window | grep mCurrentFocus | tail -1" | tr -d '\r')
case $f in *dev.mousedroid*MouseActivity*) ;; *) echo "game not focused ($f); not tapping" >&2; exit 1;; esac
adb -s "$D" shell "input swipe $1 $2 $1 $2 ${3:-300}"
