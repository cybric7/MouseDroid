#!/usr/bin/env bash
# The tracer on the test phone. usage:
#   phone.sh on <libaktrace.so>   real library becomes libAkReal.so, the tracer takes its name
#   phone.sh off                  the real library gets its name back, the tracer is removed
#   phone.sh pull <name>          soundtrace.txt / soundtrace_counts.txt -> work/sound/<name>.*
#   phone.sh run                  start the game with a clean logcat
S=${ADB_SERIAL:-adb-RFGL7221FCD-jeyYxY._adb-tls-connect._tcp}
PKG=dev.mousedroid
ROOT=$(cd "$(dirname "$0")/../../.." && pwd)
sh_() { MSYS_NO_PATHCONV=1 adb -s "$S" shell "$@"; }
case $1 in
on)
    sh_ "am force-stop $PKG"
    MSYS_NO_PATHCONV=1 adb -s "$S" push "$(cygpath -m "$2")" /data/local/tmp/libaktrace.so | tail -1
    # the game loads files/wwise only when the launcher's Sound choice is Wwise (GameCode.wantsWwise)
    sh_ "chmod 644 /data/local/tmp/libaktrace.so; run-as $PKG sh -c 'echo wwise > files/sound_engine; cd files/wwise && { [ -f libAkReal.so ] || mv libAkUnitySoundEngine.so libAkReal.so; } && cp /data/local/tmp/libaktrace.so libAkUnitySoundEngine.so && chmod 600 libAkUnitySoundEngine.so && ls -la'" ;;
off)
    sh_ "am force-stop $PKG; run-as $PKG sh -c 'echo builtin > files/sound_engine; cd files/wwise && [ -f libAkReal.so ] && mv -f libAkReal.so libAkUnitySoundEngine.so; ls -la'" ;;
pull)
    for f in soundtrace.txt soundtrace_counts.txt; do
        MSYS_NO_PATHCONV=1 adb -s "$S" pull "/sdcard/Android/data/$PKG/files/$f" "$(cygpath -m "$ROOT/work/sound/$2.${f#soundtrace}")" | tail -1
    done ;;
run)
    sh_ "am force-stop $PKG; logcat -c; input keyevent KEYCODE_WAKEUP; am start -n $PKG/dev.mousedroid.shell.MouseActivity" ;;
*) sed -n 2,6p "$0" ;;
esac
