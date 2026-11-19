#!/usr/bin/env bash
# What is on the phone's screen as text, for driving the launcher and system dialogs from the PC:
#   ui.sh              lists every labelled view: bounds, class, text
#   ui.sh tap <text>   taps the middle of the first view whose text contains <text>
ROOT=$(cd "$(dirname "$0")/.." && pwd); D=${ADB_SERIAL:-10.100.102.14:35615}
MSYS_NO_PATHCONV=1 adb -s "$D" shell "uiautomator dump /sdcard/ui.xml >/dev/null && cat /sdcard/ui.xml" > "$ROOT/work/ui.xml"
"$ROOT/.cache/venv/Scripts/python" "$ROOT/tools/ui.py" "$ROOT/work/ui.xml" "$@" | while read -r line; do
    case $line in
        TAP\ *) set -- $line; adb -s "$D" shell input tap "$2" "$3"; echo "tapped $2 $3" ;;
        *) echo "$line" ;;
    esac
done
