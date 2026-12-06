#!/bin/bash
set -euo pipefail
SDK=/home/user/android-sdk; BT=$SDK/build-tools/35.0.1; JAR=$SDK/platforms/android-35/android.jar
cd /home/user/app; M=app/src/main; O=build; rm -rf $O; mkdir -p $O/res $O/gen $O/cls $O/dex
$BT/aapt2 compile --dir $M/res -o $O/res/
$BT/aapt2 link -I $JAR --manifest $M/AndroidManifest.xml -o $O/base.apk --java $O/gen -A $M/assets -0 mp3 -0 json -0 woff2 $O/res/*.flat --auto-add-overlay
javac -source 11 -target 11 -encoding UTF-8 -Xlint:-options -classpath $JAR -d $O/cls $(find $M/java $O/gen -name '*.java')
$BT/d8 --release --min-api 26 --lib $JAR --output $O/dex $(find $O/cls -name '*.class')
cp $O/base.apk $O/unsigned.apk; (cd $O/dex && zip -q -0 ../unsigned.apk classes.dex)
$BT/zipalign -f -p 4 $O/unsigned.apk $O/aligned.apk
$BT/apksigner sign --ks /mnt/project-files/audiobooks/app-signing/release.jks --ks-key-alias unmeasured --ks-pass file:/mnt/project-files/audiobooks/app-signing/keystore-password.txt --out $O/UNMEASURED.apk $O/aligned.apk
$BT/apksigner verify $O/UNMEASURED.apk && ls -la $O/UNMEASURED.apk
