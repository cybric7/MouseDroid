#!/usr/bin/env bash
# usage: urp.sh "info" | "vol=1" | "scale=0.7" ...   (see tools/compat/Urp.cs); prints the game's answer
export MSYS_NO_PATHCONV=1
D=${ADB_SERIAL:-10.100.102.14:35615}; F=/sdcard/Android/data/dev.mousedroid/files
adb -s "$D" shell "rm -f $F/dump/urp.txt; echo '$*' > $F/urp.tmp; chmod 666 $F/urp.tmp; mv $F/urp.tmp $F/urp"
for i in 1 2 3 4 5 6; do sleep 1; adb -s "$D" shell "cat $F/dump/urp.txt 2>/dev/null" | grep . && exit 0; done
echo "no answer"; exit 1
