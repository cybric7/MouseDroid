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
    <!-- "Choose folder": the player's own copy of the game is read where they put it (launcher/GameFiles). -->
    <uses-permission android:name="android.permission.MANAGE_EXTERNAL_STORAGE" />
    <application android:label="@string/app_name" android:hasCode="true"
                 android:extractNativeLibs="true" android:largeHeap="true"
                 android:debuggable="true" android:appCategory="game">
        <!-- As a Unity build with "Start in fullscreen mode" writes it: no system bars. -->
        <meta-data android:name="unity.launch-fullscreen" android:value="true" />
        <!-- The window extensions library every foldable ships as a system shared library:
             where the fold is and whether it is half open (shell/FoldInfo.java). Optional, so
             devices without it install the app all the same and simply report no fold. -->
        <uses-library android:name="androidx.window.extensions" android:required="false" />
        <!-- The launcher (Play, Steam sign-in, cloud saves) is the app icon. It runs in its own
             process so it outlives the game, whose process ends when the player quits; it then
             resumes and uploads the saves. tools/apk/src/dev/mousedroid/launcher -->
        <activity android:name="dev.mousedroid.launcher.LauncherActivity"
            android:exported="true" android:process=":launcher"
            android:theme="@android:style/Theme.Material.NoActionBar"
            android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden|density">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
        <activity android:name="dev.mousedroid.launcher.LoginActivity"
            android:exported="false" android:process=":launcher"
            android:theme="@android:style/Theme.Material.NoActionBar"
            android:windowSoftInputMode="adjustResize"
            android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden|density" />
        <!-- The game. Exported so tools/deploy.sh can still start it directly. -->
        <activity android:name="dev.mousedroid.shell.MouseActivity"
            android:exported="true" android:launchMode="singleTask"
            android:configChanges="mcc|mnc|locale|touchscreen|keyboard|keyboardHidden|navigation|orientation|screenLayout|uiMode|screenSize|smallestScreenSize|fontScale|layoutDirection|density"
            android:screenOrientation="sensorLandscape"
            android:resizeableActivity="true"
            android:theme="@android:style/Theme.NoTitleBar.Fullscreen">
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

# Licences of what is built into the APK (the frame generation engine is MIT).
mkdir -p "$W/assets/licenses"
cp "$ROOT/tools/framegen/bloodframe-LICENSE.md" "$W/assets/licenses/"
"$BT/aapt2.exe" compile -o "$(win "$W/res.zip")" --dir "$(win "$W/res")"
"$BT/aapt2.exe" link -o "$(win "$W/base.apk")" -I "$(win "$ANDROID_JAR")" \
    --manifest "$(win "$W/AndroidManifest.xml")" -R "$(win "$W/res.zip")" -A "$(win "$W/assets")" --auto-add-overlay

# The launcher's libraries (JavaSteam + Kotlin/ktor/protobuf, ZXing): tools/apk/fetch_launcher_deps.sh.
DEPS=${LAUNCHER_DEPS:-"$ROOT/.cache/launcher-deps"}
[ -f "$DEPS/javasteam-1.8.0.jar" ] && [ -f "$DEPS/zstd-jni-1.5.7-3.jar" ] || bash "$HERE/fetch_launcher_deps.sh"
DEP_JARS=("$DEPS"/*.jar)
CP="$(win "$VAR/Classes/classes.jar");$(win "$ANDROID_JAR")"
for j in "${DEP_JARS[@]}"; do CP="$CP;$(win "$j")"; done
"$JDK/javac.exe" --release 17 -nowarn -encoding UTF-8 -cp "$CP" -d "$(win "$W/classes")" \
    "$(win "$AP/Source/com/unity3d/player/UnityPlayerActivity.java")" \
    $(for f in "$HERE"/src/dev/mousedroid/shell/*.java "$HERE"/src/dev/mousedroid/launcher/*.java; do win "$f"; done)
"$JDK/jar.exe" --create --file "$(win "$W/activity.jar")" -C "$(win "$W/classes")" .
# The libraries never change between builds: dexed once, cached by their names and sizes, and
# merged with the app's own classes (d8 takes dex as input).
KEY=$(for j in "${DEP_JARS[@]}"; do stat -c '%n %s' "$j"; done | sha256sum | cut -c1-16)
DEXCACHE="$ROOT/.cache/launcher-dex/$KEY"
if [ ! -f "$DEXCACHE/.done" ]; then
    echo "dexing launcher libraries (cached as $KEY)"
    rm -rf "$ROOT/.cache/launcher-dex"; mkdir -p "$DEXCACHE"
    "$BT/d8.bat" --release --min-api 29 --lib "$(win "$ANDROID_JAR")" --output "$(win "$DEXCACHE")" \
        $(for j in "${DEP_JARS[@]}"; do win "$j"; done)
    touch "$DEXCACHE/.done"
fi
"$BT/d8.bat" --min-api 29 --lib "$(win "$ANDROID_JAR")" --output "$(win "$W/dex")" \
    "$(win "$W/activity.jar")" "$(win "$VAR/Classes/classes.jar")" \
    $(for d in "$DEXCACHE"/classes*.dex; do win "$d"; done)

cp "$VAR/Libs/arm64-v8a/libmain.so" "$VAR/Libs/arm64-v8a/libunity.so" "$W/lib/arm64-v8a/"
"$NDK_BIN/llvm-strip.exe" --strip-unneeded -o "$(win "$W/lib/arm64-v8a/libil2cpp.so")" "$(win "$LIBIL2CPP")"
cp "$STUBS"/*.so "$W/lib/arm64-v8a/"
cp "$DEPS"/jni/arm64-v8a/*.so "$W/lib/arm64-v8a/"   # zstd-jni, for the launcher's Steam downloads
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

# Lossless Scaling frame generation: the engine and this port's side of it (tools/framegen).
# No Lossless Scaling code or shaders: those come from the Lossless.dll the player picks.
bash "$ROOT/tools/framegen/build_framegen.sh" "$W/lib/arm64-v8a" | tail -2

cp "$W/base.apk" "$W/unsigned.apk"
( cd "$W" && "$JDK/jar.exe" --update --no-compress --file unsigned.apk -C dex . lib )
"$BT/zipalign.exe" -f -p 16 "$(win "$W/unsigned.apk")" "$(win "$W/aligned.apk")"

KS="$ROOT/.cache/debug.keystore"
[ -f "$KS" ] || "$JDK/keytool.exe" -genkeypair -keystore "$(win "$KS")" -storepass android -keypass android \
    -alias mousedroid -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=MouseDroid dev" >/dev/null
"$BT/apksigner.bat" sign --ks "$(win "$KS")" --ks-pass pass:android --key-pass pass:android \
    --out "$(win "$OUT_APK")" "$(win "$W/aligned.apk")"
ls -la "$OUT_APK"
