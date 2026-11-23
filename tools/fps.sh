#!/usr/bin/env bash
# fps.sh ["<urp.sh tokens>"] -- optionally apply urp.sh tokens (e.g. "fps=60 vsync=0"), then measure the
# frames/s the game really presents for 5 s (SurfaceFlinger timestats) + the frame-interval histogram
export MSYS_NO_PATHCONV=1; D=${ADB_SERIAL:-10.100.102.14:35615}
[ -n "$1" ] && bash "$(dirname "$0")/urp.sh" "$1" | tail -2 | head -1
sleep 2; adb -s "$D" shell dumpsys SurfaceFlinger --timestats -clear -enable >/dev/null; sleep 5
adb -s "$D" shell dumpsys SurfaceFlinger --timestats -dump | awk '/layerName = .*mousedroid.shell.MouseActivity\]@0\(BLAST\)/{f=1} f&&/totalFrames/{print "  presented " $3/5 " fps"} f&&/present2present histogram/{getline; s=""; n=split($0,a," "); for(i=1;i<=n;i++){split(a[i],b,"="); if(b[2]>0) s=s" "b[1]"x"b[2]}; print "  intervals" s; exit}'
