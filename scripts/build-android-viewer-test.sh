#!/usr/bin/env bash
# Builds build-android/msga-viewer-test.apk (FileViewer alone): [--install]
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/android-sdk}}
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
JAR=$(ls -d "$SDK"/platforms/android-3[0-9] | sort -V | tail -1)/android.jar
MIN_SDK=30
OUT=$ROOT/build-android
STAGE=$OUT/viewer-test
APK=$OUT/msga-viewer-test.apk
KEYSTORE=$HOME/.android/debug.keystore

rm -rf "$STAGE"
mkdir -p "$STAGE/classes" "$STAGE/dex" "$STAGE/gen"
"$BT/aapt2" compile --dir "$ROOT/packaging/android/res" -o "$STAGE/res.zip"
"$BT/aapt2" link -o "$STAGE/base.apk" -I "$JAR" \
    --manifest "$ROOT/packaging/android/viewer-test/AndroidManifest.xml" \
    --rename-manifest-package msga.android.viewertest \
    -A "$ROOT/packaging/android/assets" --java "$STAGE/gen" \
    --min-sdk-version $MIN_SDK --target-sdk-version 35 "$STAGE/res.zip"
javac -source 8 -target 8 -Xlint:-options -bootclasspath "$JAR:$BT/core-lambda-stubs.jar" \
    -d "$STAGE/classes" "$ROOT/packaging/android/java/msga/android/FileViewer.java" \
    "$ROOT/packaging/android/java/msga/android/CodecPlayer.java" \
    $(find "$ROOT/packaging/android/viewer-test/java" "$STAGE/gen" -name '*.java')
"$BT/d8" --min-api $MIN_SDK --lib "$JAR" --output "$STAGE/dex" $(find "$STAGE/classes" -name '*.class')
python3 -I - "$STAGE/base.apk" "$STAGE/dex/classes.dex" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "a", zipfile.ZIP_DEFLATED) as z:
    z.write(sys.argv[2], "classes.dex")
PY
"$BT/zipalign" -f -p 4 "$STAGE/base.apk" "$STAGE/aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --out "$APK" "$STAGE/aligned.apk"
echo "$APK"
if [ "${1:-}" = --install ]; then
    "$SDK/platform-tools/adb" install -r "$APK"
fi
