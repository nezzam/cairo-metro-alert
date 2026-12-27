#!/bin/bash
# Build app-debug.apk with aapt2/javac/d8/apksigner (no Gradle, no network at build time
# beyond the one-time SDK download). Fully offline app: no INTERNET permission.
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/rea/jdk}"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="${ANDROID_HOME:-$HOME/workspace/tools/android-sdk}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
rm -rf build && mkdir -p build/res build/gen build/classes build/dex
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/app-unsigned.apk -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml build/res.zip \
  --java build/gen --min-sdk-version 26 --target-sdk-version 34
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 \
  -cp "$ANDROID_JAR" -d build/classes \
  $(find src build/gen -name '*.java')
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output build/dex \
  $(find build/classes -name '*.class')
cd build/dex && zip -q ../app-unsigned.apk classes.dex && cd ../..
if [ ! -f debug.keystore ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore debug.keystore -storepass android \
    -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=EG" >/dev/null 2>&1
fi
"$BT/zipalign" -f 4 build/app-unsigned.apk build/app-aligned.apk
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out app-debug.apk build/app-aligned.apk
"$BT/apksigner" verify --verbose app-debug.apk
"$BT/aapt2" dump badging app-debug.apk > build/badging.txt
head -8 build/badging.txt
ls -lh app-debug.apk
