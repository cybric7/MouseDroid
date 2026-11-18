#!/usr/bin/env bash
# Build the MouseDroid shell APK: Unity's Android player, MouseActivity, the
# converted libil2cpp.so and the native stubs. No game data goes in here; that
# is data.apk (make_data.py), pushed beside it.
#
# usage: build_apk.sh <libil2cpp.so> <stubs dir> <out.apk>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
LIBIL2CPP=$1; STUBS=$2; OUT_APK=$3

PKG=${PKG:-dev.mousedroid}
SDK="$LOCALAPPDATA/Android/Sdk"; SDK=$(cygpath -u "$SDK")
BT="$SDK/build-tools/36.0.0"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
NDK_BIN="$SDK/ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/bin"
JDK=$(ls -d "$HOME"/.cache/silksong/jdk17/*/bin | head -1)
AP="$ROOT/.cache/unity-6000.3.13f1/android"
VAR="$AP/Variations/il2cpp/Release"
W="$ROOT/work/apk"
win() { cygpath -w "$1"; }

rm -rf "$W"; mkdir -p "$W/res/values" "$W/classes" "$W/dex" "$W/lib/arm64-v8a"

cat > "$W/AndroidManifest.xml" <<EOF
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="$PKG" android:versionCode="1" android:versionName="0.1-dev">
    <uses-sdk android:minSdkVersion="29" android:targetSdkVersion="33" />
    <uses-feature android:glEsVersion="0x00030002" android:required="true" />
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.VIBRATE" />
    <application android:label="@string/app_name" android:hasCode="true"
                 android:extractNativeLibs="true" android:largeHeap="true"
                 android:debuggable="true" android:appCategory="game">
        <activity android:name="dev.mousedroid.shell.MouseActivity"
            android:exported="true" android:launchMode="singleTask"
            android:configChanges="mcc|mnc|locale|touchscreen|keyboard|keyboardHidden|navigation|orientation|screenLayout|uiMode|screenSize|smallestScreenSize|fontScale|layoutDirection|density"
            android:screenOrientation="sensorLandscape"
            android:resizeableActivity="true"
            android:theme="@android:style/Theme.NoTitleBar.Fullscreen">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
            <meta-data android:name="unityplayer.UnityActivity" android:value="true" />
        </activity>
    </application>
</manifest>
EOF
cat > "$W/res/values/strings.xml" <<EOF
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">MOUSE</string>
    <string name="game_view_content_description">Game view</string>
</resources>
EOF

"$BT/aapt2.exe" compile -o "$(win "$W/res.zip")" --dir "$(win "$W/res")"
"$BT/aapt2.exe" link -o "$(win "$W/base.apk")" -I "$(win "$ANDROID_JAR")" \
    --manifest "$(win "$W/AndroidManifest.xml")" -R "$(win "$W/res.zip")" --auto-add-overlay

CP="$(win "$VAR/Classes/classes.jar");$(win "$ANDROID_JAR")"
"$JDK/javac.exe" --release 17 -nowarn -cp "$CP" -d "$(win "$W/classes")" \
    "$(win "$AP/Source/com/unity3d/player/UnityPlayerActivity.java")" \
    "$(win "$HERE/src/dev/mousedroid/shell/MouseActivity.java")"     "$(win "$HERE/src/dev/mousedroid/shell/Diag.java")"
"$JDK/jar.exe" --create --file "$(win "$W/activity.jar")" -C "$(win "$W/classes")" .
"$BT/d8.bat" --min-api 29 --lib "$(win "$ANDROID_JAR")" --output "$(win "$W/dex")" \
    "$(win "$W/activity.jar")" "$(win "$VAR/Classes/classes.jar")"

cp "$VAR/Libs/arm64-v8a/libmain.so" "$VAR/Libs/arm64-v8a/libunity.so" "$W/lib/arm64-v8a/"
"$NDK_BIN/llvm-strip.exe" --strip-unneeded -o "$(win "$W/lib/arm64-v8a/libil2cpp.so")" "$(win "$LIBIL2CPP")"
cp "$STUBS"/*.so "$W/lib/arm64-v8a/"
# Wwise: the real Android sound engine and the two plug-ins MOUSE's banks name, from the
# Wwise Unity integration (Audiokinetic Launcher; not redistributable, so not in the repo).
WWISE=${WWISE_PLUGINS:-"$ROOT/.cache/wwise-unity/Assets/Wwise/API/Runtime/Plugins/Android/arm64-v8a"}
rm -f "$W/lib/arm64-v8a/libAkUnitySoundEngine.so"
if [ -f "$WWISE/${WWISE_CONFIG:-Profile}/libAkUnitySoundEngine.so" ]; then
    cp "$WWISE/${WWISE_CONFIG:-Profile}/libAkUnitySoundEngine.so" "$WWISE/DSP/libMasteringSuite.so" "$WWISE/DSP/libAkMotion.so" "$W/lib/arm64-v8a/"
else
    echo "NO-WWISE: no Wwise Android library at $WWISE: the game will have no sound" >&2
fi
"$NDK_BIN/clang.exe" --target=aarch64-linux-android29 -shared -fPIC -O2 -fno-omit-frame-pointer     -Wl,-z,max-page-size=16384 -o "$(win "$W/lib/arm64-v8a/libmousediag.so")" "$(win "$HERE/diag/mousediag.c")" -llog

cp "$W/base.apk" "$W/unsigned.apk"
( cd "$W" && "$JDK/jar.exe" --update --no-compress --file unsigned.apk -C dex . lib )
"$BT/zipalign.exe" -f -p 16 "$(win "$W/unsigned.apk")" "$(win "$W/aligned.apk")"

KS="$ROOT/.cache/debug.keystore"
[ -f "$KS" ] || "$JDK/keytool.exe" -genkeypair -keystore "$(win "$KS")" -storepass android -keypass android \
    -alias mousedroid -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=MouseDroid dev" >/dev/null
"$BT/apksigner.bat" sign --ks "$(win "$KS")" --ks-pass pass:android --key-pass pass:android \
    --out "$(win "$OUT_APK")" "$(win "$W/aligned.apk")"
ls -la "$OUT_APK"
