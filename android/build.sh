#!/bin/bash
# Builds the Narrato Android app (android/build/Narrato.apk) without Gradle, straight from SDK tools.
# The app makes no speech itself: books are turned into audio by Narrato Brain on the PC.
#   ANDROID_HOME    Android SDK with build-tools 35.0.1 and platforms/android-35
#   BOOK_ASSETS     optional folder with www/book.json + audio/*.mp3 for a built-in audiobook
#   KEYSTORE, KEYSTORE_PASS_FILE   signing key (alias "unmeasured"); keep the same key for updates
set -euo pipefail
SDK=${ANDROID_HOME:-/home/user/android-sdk}; BT=$SDK/build-tools/35.0.1; JAR=$SDK/platforms/android-35/android.jar
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$(dirname "$HERE"); M=$HERE/app/src/main; O=$HERE/build
rm -rf "$O"; mkdir -p "$O/res" "$O/gen" "$O/cls" "$O/dex" "$O/assets"
cp -r "$M/assets/." "$O/assets/"
if [ -n "${BOOK_ASSETS:-}" ]; then cp "$BOOK_ASSETS/www/book.json" "$O/assets/www/"; cp -r "$BOOK_ASSETS/audio" "$O/assets/"; fi
$BT/aapt2 compile --dir "$M/res" -o "$O/res/"
$BT/aapt2 link -I "$JAR" --manifest "$M/AndroidManifest.xml" -o "$O/base.apk" --java "$O/gen" -A "$O/assets" -0 mp3 -0 json -0 woff2 -0 wasm -0 onnx "$O"/res/*.flat --auto-add-overlay
javac -source 11 -target 11 -encoding UTF-8 -Xlint:-options -classpath "$JAR" -d "$O/cls" $(find "$M/java" "$O/gen" -name '*.java')
$BT/d8 --release --min-api 26 --lib "$JAR" --output "$O/dex" $(find "$O/cls" -name '*.class')
cp "$O/base.apk" "$O/unsigned.apk"; (cd "$O/dex" && zip -q -0 ../unsigned.apk classes.dex)
$BT/zipalign -f -p 4 "$O/unsigned.apk" "$O/aligned.apk"
$BT/apksigner sign --ks "$KEYSTORE" --ks-key-alias unmeasured --ks-pass "file:$KEYSTORE_PASS_FILE" --out "$O/Narrato.apk" "$O/aligned.apk"
$BT/apksigner verify "$O/Narrato.apk" && ls -la "$O/Narrato.apk"
