#!/usr/bin/env bash
# The built-in sound engine in the game on the test phone, without a new APK. usage:
#   phone.sh on [<libmousesound.so>]   the player's Wwise in <files>/wwise moves to <files>/wwise_real,
#                                      the engine takes the sound engine's name there, and the
#                                      game is set to load <files>/wwise (sound_engine = wwise)
#   phone.sh off                       the player's Wwise back, the APK's engine chosen again
#   phone.sh run                       start the game with a clean logcat
#   phone.sh pull <name>               the engine's log -> work/sound/<name>.log, logcat -> <name>.logcat
#   phone.sh tool <args>               push work/sound/msetool and run it in /data/local/tmp
S=${ADB_SERIAL:-adb-RFGL7221FCD-jeyYxY._adb-tls-connect._tcp}
PKG=dev.mousedroid
ROOT=$(cd "$(dirname "$0")/../../.." && pwd)
sh_() { MSYS_NO_PATHCONV=1 adb -s "$S" shell "$@"; }
case $1 in
on)
    so=${2:-"$ROOT/work/sound/engine-out/libmousesound.so"}
    sh_ "am force-stop $PKG"
    MSYS_NO_PATHCONV=1 adb -s "$S" push "$(cygpath -m "$so")" /data/local/tmp/libmousesound.so | tail -1
    sh_ "chmod 644 /data/local/tmp/libmousesound.so; run-as $PKG sh -c 'echo wwise > files/sound_engine; mkdir -p files/wwise_real && cd files/wwise && for f in libAkUnitySoundEngine.so libMasteringSuite.so libAkMotion.so; do [ -f ../wwise_real/\$f ] || { [ -f \$f ] && mv \$f ../wwise_real/\$f; }; done; cp /data/local/tmp/libmousesound.so libAkUnitySoundEngine.so && chmod 600 libAkUnitySoundEngine.so && ls -la . ../wwise_real'" ;;
off)
    sh_ "am force-stop $PKG; run-as $PKG sh -c 'echo builtin > files/sound_engine; cd files/wwise && for f in libAkUnitySoundEngine.so libMasteringSuite.so libAkMotion.so; do [ -f ../wwise_real/\$f ] && mv -f ../wwise_real/\$f \$f; done; ls -la'" ;;
run)
    sh_ "am force-stop $PKG; logcat -c; input keyevent KEYCODE_WAKEUP; am start -n $PKG/dev.mousedroid.shell.MouseActivity" ;;
pull)
    MSYS_NO_PATHCONV=1 adb -s "$S" pull "/sdcard/Android/data/$PKG/files/mousesound_log.txt" "$(cygpath -m "$ROOT/work/sound/$2.log")" | tail -1
    sh_ "logcat -d -v time" > "$ROOT/work/sound/$2.logcat" ;;
tool)
    shift
    MSYS_NO_PATHCONV=1 adb -s "$S" push "$(cygpath -m "$ROOT/work/sound/msetool")" /data/local/tmp/msetool | tail -1
    sh_ "chmod 755 /data/local/tmp/msetool; cd /data/local/tmp && ./msetool $*" ;;
*) sed -n 2,8p "$0" ;;
esac
