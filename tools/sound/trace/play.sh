#!/usr/bin/env bash
# A minute or two of touch input in gameplay, for the call trace: walk, look, fire, jump, dash,
# kick, open and close the pause menu. Never touches "Use" (the save typewriter is a Use away).
# Coordinates are the Fold's inner screen, 2504x2256, default control layout.
S=${ADB_SERIAL:-adb-RFGL7221FCD-jeyYxY._adb-tls-connect._tcp}
t() { MSYS_NO_PATHCONV=1 adb -s "$S" shell "$1"; }
focus() { t "dumpsys window | grep mCurrentFocus | tail -1" | grep -q "dev.mousedroid.*MouseActivity"; }
SX=376; SY=1578
for round in 1 2 3; do
    focus || { echo "game not focused; stopping"; exit 1; }
    t "input swipe $SX $SY $((SX - 220)) $SY 2500"            # strafe left
    t "input swipe $SX $SY $SX $((SY + 220)) 2500"            # back
    t "input swipe 1500 1100 1900 1100 600"                   # look right
    t "input swipe 2178 1352 2178 1352 250"                   # fire
    t "input swipe $SX $SY $SX $((SY - 220)) 3000"            # forward
    t "input swipe 2341 1840 2341 1840 200"                   # jump
    t "input swipe 1753 1986 1753 1986 200"                   # dash
    t "input swipe 2379 946 2379 946 200"                     # kick
    t "input swipe 1500 1100 1100 1100 600"                   # look left
    t "input swipe 2178 1352 2178 1352 250"                   # fire
    t "input swipe $SX $SY $((SX + 220)) $SY 2500"            # strafe right
    sleep 2
done
focus || exit 1
t "input swipe 1502 168 1502 168 250"                         # Pause
sleep 4
t "input keyevent KEYCODE_ESCAPE"                             # back to the game
sleep 3
