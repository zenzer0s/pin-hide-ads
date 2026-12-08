#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
BT="${ANDROID_BUILD_TOOLS:-$(ls -d "$SDK"/build-tools/* | sort -V | tail -n 1)}"
ANDROID_JAR="${ANDROID_PLATFORM_JAR:-$(ls -d "$SDK"/platforms/android-*/android.jar | sort -V | tail -n 1)}"

OUT="$DIR/build"
rm -rf "$OUT"
mkdir -p "$OUT/stub_classes" "$OUT/app_classes" "$OUT/dex" "$OUT/res_flat"

javac --release 11 -cp "$ANDROID_JAR" -d "$OUT/stub_classes" \
    $(find "$DIR/stub" -name '*.java')

javac --release 11 -cp "$ANDROID_JAR:$OUT/stub_classes" -d "$OUT/app_classes" \
    $(find "$DIR/src" -name '*.java')

"$BT/d8" --min-api 26 --lib "$ANDROID_JAR" --output "$OUT/dex" \
    $(find "$OUT/app_classes" -name '*.class')

"$BT/aapt2" compile --dir "$DIR/res" -o "$OUT/res_flat/res.zip"
"$BT/aapt2" link \
    -I "$ANDROID_JAR" \
    --manifest "$DIR/AndroidManifest.xml" \
    -A "$DIR/assets" \
    -o "$OUT/unsigned.apk" \
    "$OUT/res_flat/res.zip"

(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)

"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

KS="$DIR/debug.keystore"
if [ ! -f "$KS" ]; then
    keytool -genkeypair -v -keystore "$KS" -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=PinHideAds,O=Local,C=IN" >/dev/null 2>&1
fi

"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias androiddebugkey --out "$OUT/pin-hide-ads.apk" "$OUT/aligned.apk"

echo "Built: $OUT/pin-hide-ads.apk"
