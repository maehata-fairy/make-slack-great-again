#!/usr/bin/env bash
# Builds build-android/msga.apk, or msga-release.apk with --release: [--release] [--install]
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/android-sdk}}
NDK=${ANDROID_NDK_HOME:-$(ls -d "$SDK"/ndk/* | sort -V | tail -1)}
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
JAR=$(ls -d "$SDK"/platforms/android-3[0-9] | sort -V | tail -1)/android.jar
ABI=${ABI:-arm64-v8a}
MIN_SDK=30
TARGET_SDK=35
TYPE=Debug
INSTALL=0
for a in "$@"; do
    case $a in
    --release) TYPE=MinSizeRel ;;
    --install) INSTALL=1 ;;
    *) echo "unknown option: $a" >&2; exit 2 ;;
    esac
done

if command -v cmake >/dev/null; then
    CMAKE=cmake
else
    CMAKE=$(ls -d "$SDK"/cmake/*/bin/cmake | sort -V | tail -1)
fi

OUT=$ROOT/build-android
BUILD=$OUT/$ABI-$TYPE
STAGE=$OUT/stage
VERSION=$(sed -n 's/^set(MSGA_VERSION "\{0,1\}\([^")]*\)"\{0,1\}).*/\1/p' "$ROOT/version.cmake" | head -1)

"$CMAKE" -S "$ROOT" -B "$BUILD" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-$MIN_SDK \
    -DCMAKE_BUILD_TYPE=$TYPE -DMSGA_PCH=OFF ${MSGA_CMAKE_ARGS:-}
"$CMAKE" --build "$BUILD" --target msga

rm -rf "$STAGE"
mkdir -p "$STAGE/classes" "$STAGE/dex" "$STAGE/gen" "$STAGE/apk/lib/$ABI"

"$BT/aapt2" compile --dir "$ROOT/packaging/android/res" -o "$STAGE/res.zip"
"$BT/aapt2" link -o "$STAGE/base.apk" -I "$JAR" \
    --manifest "$ROOT/packaging/android/AndroidManifest.xml" \
    -A "$ROOT/packaging/android/assets" --java "$STAGE/gen" \
    --min-sdk-version $MIN_SDK --target-sdk-version $TARGET_SDK \
    --version-code "${VERSION:-1}" --version-name "${VERSION:-0}" "$STAGE/res.zip"

find "$ROOT/packaging/android/java" "$STAGE/gen" -name '*.java' >"$STAGE/sources.txt"
javac -source 8 -target 8 -Xlint:-options -bootclasspath "$JAR:$BT/core-lambda-stubs.jar" -d "$STAGE/classes" @"$STAGE/sources.txt"
"$BT/d8" --min-api $MIN_SDK --lib "$JAR" --output "$STAGE/dex" $(find "$STAGE/classes" -name '*.class')

"$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip --strip-unneeded \
    -o "$STAGE/apk/lib/$ABI/libmsga.so" "$BUILD/app/screens/shell/libmsga.so"
cp "$STAGE/dex/classes.dex" "$STAGE/apk/"
python3 -I - "$STAGE/base.apk" "$STAGE/apk" <<'PY'
import os, sys, zipfile
apk, top = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, "a", zipfile.ZIP_DEFLATED) as z:
    for d, _, files in os.walk(top):
        for f in files:
            path = os.path.join(d, f)
            z.write(path, os.path.relpath(path, top))
PY

"$BT/zipalign" -f -p 4 "$STAGE/base.apk" "$STAGE/aligned.apk"
if [ $TYPE = Debug ]; then
    KEYSTORE=${MSGA_KEYSTORE:-$HOME/.android/debug.keystore}
    APK=$OUT/msga.apk
    if [ ! -f "$KEYSTORE" ]; then
        mkdir -p "$(dirname "$KEYSTORE")"
        keytool -genkeypair -keystore "$KEYSTORE" -storepass android -alias androiddebugkey \
            -keypass android -keyalg RSA -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
    fi
    PASS=(--ks-pass pass:android)
else
    KEYSTORE=${MSGA_KEYSTORE:-$HOME/.android/msga-release.jks}
    PASS_FILE=${MSGA_KEYSTORE_PASS_FILE:-$KEYSTORE.pass}
    APK=$OUT/msga-release.apk
    if [ ! -f "$KEYSTORE" ] || [ ! -f "$PASS_FILE" ]; then
        echo "release signing needs $KEYSTORE and $PASS_FILE" >&2
        exit 1
    fi
    PASS=(--ks-pass "file:$PASS_FILE")
fi
"$BT/apksigner" sign --ks "$KEYSTORE" "${PASS[@]}" --out "$APK" "$STAGE/aligned.apk"
"$BT/apksigner" verify "$APK"
echo "$APK"

if [ $INSTALL = 1 ]; then
    "$SDK/platform-tools/adb" install -r "$APK"
fi
