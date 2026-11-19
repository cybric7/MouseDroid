#!/usr/bin/env bash
# Stage the launcher's Java libraries (JavaSteam and what it needs, ZXing for the QR code) in
# .cache/launcher-deps. Third-party jars: not committed.
#
# They are the same set SilksongAndroid's launcher resolves with Gradle
# (src/SilksongLauncher.Launcher: `:app:collectRuntimeDeps` -> app/build/outputs/runtime-deps),
# minus what only its depot download / .NET pieces use. Copied from there when that build exists
# (SILKSONG_DEPS), otherwise downloaded from Maven Central by exact version.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OUT="$ROOT/.cache/launcher-deps"
SRC=${SILKSONG_DEPS:-/d/Games/SilksongAndroid/src/SilksongLauncher.Launcher/app/build/outputs/runtime-deps}

# group:artifact:version  (jar name = artifact-version.jar)
DEPS="
in.dragonbra:javasteam:1.8.0
com.google.protobuf:protobuf-java:4.31.1
org.bouncycastle:bcprov-jdk18on:1.78.1
com.google.zxing:core:3.5.3
org.jetbrains.kotlin:kotlin-stdlib:2.2.21
org.jetbrains.kotlin:kotlin-stdlib-jdk7:2.2.21
org.jetbrains.kotlin:kotlin-stdlib-jdk8:2.2.21
org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.10.2
org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2
org.jetbrains.kotlinx:kotlinx-coroutines-slf4j:1.10.2
org.jetbrains.kotlinx:kotlinx-io-core-jvm:0.8.0
org.jetbrains.kotlinx:kotlinx-io-bytestring-jvm:0.8.0
org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.9.0
org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.9.0
io.ktor:ktor-client-cio-jvm:3.3.3
io.ktor:ktor-client-core-jvm:3.3.3
io.ktor:ktor-client-websockets-jvm:3.3.3
io.ktor:ktor-events-jvm:3.3.3
io.ktor:ktor-http-cio-jvm:3.3.3
io.ktor:ktor-http-jvm:3.3.3
io.ktor:ktor-io-jvm:3.3.3
io.ktor:ktor-network-jvm:3.3.3
io.ktor:ktor-network-tls-jvm:3.3.3
io.ktor:ktor-serialization-jvm:3.3.3
io.ktor:ktor-sse-jvm:3.3.3
io.ktor:ktor-utils-jvm:3.3.3
io.ktor:ktor-websocket-serialization-jvm:3.3.3
io.ktor:ktor-websockets-jvm:3.3.3
com.squareup.okio:okio-jvm:3.16.4
org.slf4j:slf4j-api:2.0.17
org.jetbrains:annotations:23.0.0
commons-codec:commons-codec:1.17.1
commons-io:commons-io:2.16.1
org.apache.commons:commons-lang3:3.20.0
org.apache.commons:commons-compress:1.27.1
org.tukaani:xz:1.9
"
# okhttp 5 for Android ships as an AAR; Gradle's collectRuntimeDeps saved its classes as okhttp-release.jar.
EXTRA_FROM_SILKSONG="okhttp-release.jar okhttp-coroutines-5.3.2.jar annotation-jvm-1.9.1.jar"

mkdir -p "$OUT"
for d in $DEPS; do
    IFS=: read -r g a v <<< "$d"
    jar="$a-$v.jar"
    [ -s "$OUT/$jar" ] && continue
    if [ -s "$SRC/$jar" ]; then cp "$SRC/$jar" "$OUT/"
    else
        url="https://repo1.maven.org/maven2/${g//.//}/$a/$v/$jar"
        echo "downloading $jar"
        curl -fsSL -o "$OUT/$jar.part" "$url" && mv "$OUT/$jar.part" "$OUT/$jar"
    fi
done
for jar in $EXTRA_FROM_SILKSONG; do
    [ -s "$OUT/$jar" ] && continue
    if [ -s "$SRC/$jar" ]; then cp "$SRC/$jar" "$OUT/"
    else echo "missing $jar: build SilksongAndroid's launcher once (make dev) or copy it into $OUT" >&2; exit 1; fi
done
# zstd-jni: Steam compresses newer depot chunks with Zstandard (JavaSteam's VZstdUtil). Its
# Android build is an AAR: classes.jar and the JNI library, which build_apk.sh puts in lib/.
ZSTD=1.5.7-3
if [ ! -s "$OUT/zstd-jni-$ZSTD.jar" ] || [ ! -s "$OUT/jni/arm64-v8a/libzstd-jni-$ZSTD.so" ]; then
    mkdir -p "$OUT/jni/arm64-v8a"
    if [ -s "$SRC/zstd-jni-$ZSTD.jar" ] && [ -s "$SRC/jni/arm64-v8a/libzstd-jni-$ZSTD.so" ]; then
        cp "$SRC/zstd-jni-$ZSTD.jar" "$OUT/"
        cp "$SRC/jni/arm64-v8a/libzstd-jni-$ZSTD.so" "$OUT/jni/arm64-v8a/"
    else
        echo "downloading zstd-jni-$ZSTD.aar"
        T=$(mktemp -d)
        curl -fsSL -o "$T/zstd.aar" "https://repo1.maven.org/maven2/com/github/luben/zstd-jni/$ZSTD/zstd-jni-$ZSTD.aar"
        unzip -q -o "$T/zstd.aar" classes.jar "jni/arm64-v8a/*" -d "$T"
        cp "$T/classes.jar" "$OUT/zstd-jni-$ZSTD.jar"
        cp "$T"/jni/arm64-v8a/*.so "$OUT/jni/arm64-v8a/"
        rm -rf "$T"
    fi
fi
echo "launcher deps: $(ls "$OUT"/*.jar | wc -l) jars in $OUT"
