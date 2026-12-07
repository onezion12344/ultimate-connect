#!/bin/bash
# SDK-only build for the standalone Zion Trackpad APK.
# No Gradle, no downloads: aapt2 + javac + d8 + zipalign + apksigner.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}}"

if [ ! -d "$SDK/platforms" ]; then
  echo "Android SDK not found at $SDK (set ANDROID_HOME)" >&2
  exit 1
fi

BT_NAME="$(ls "$SDK/build-tools" 2>/dev/null | sort -n | tail -1)"
API="$(ls "$SDK/platforms" 2>/dev/null | sed -n 's/^android-\([0-9][0-9]*\)$/\1/p' | sort -n | tail -1)"
BT="$SDK/build-tools/$BT_NAME"
JAR="$SDK/platforms/android-$API/android.jar"
[ -x "$BT/aapt2" ] || { echo "aapt2 missing in $BT" >&2; exit 1; }
[ -f "$JAR" ] || { echo "android.jar missing for API $API" >&2; exit 1; }

OUT="$HERE/build/trackpad"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex"

# Use the same development key the rest of the repo signs with.
KS="$HOME/.android/debug.keystore"
[ -f "$KS" ] || KS="$ROOT/ci/debug.keystore"

echo "==> javac (API $API, build-tools $BT_NAME)"
javac -encoding UTF-8 -source 17 -target 17 -Xlint:-options \
  -classpath "$JAR" -d "$OUT/classes" \
  $(find "$HERE/src" -name '*.java' | sort)

echo "==> d8"
( cd "$OUT/classes" && jar cf "$OUT/app.jar" . )
"$BT/d8" --lib "$JAR" --min-api 28 --output "$OUT/dex" "$OUT/app.jar"

echo "==> aapt2 compile"
"$BT/aapt2" compile --dir "$HERE/res" -o "$OUT/res.zip"

echo "==> aapt2 link"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$JAR" \
  --manifest "$HERE/AndroidManifest.xml" \
  -R "$OUT/res.zip" \
  --auto-add-overlay \
  --min-sdk-version 28 --target-sdk-version 34
# Normalize the one input timestamp so repeated builds are byte-identical.
touch -t 198001010000 "$OUT/dex/classes.dex"
( cd "$OUT" && zip -q -X -j base.apk dex/classes.dex )

echo "==> zipalign + sign"
"$BT/zipalign" -f 4 "$OUT/base.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey --out "$OUT/ZionTrackpad.apk" "$OUT/aligned.apk"

rm -rf "$OUT/classes" "$OUT/dex" "$OUT/app.jar" "$OUT/base.apk" "$OUT/aligned.apk" "$OUT/res.zip"

echo "==> verify"
"$BT/apksigner" verify "$OUT/ZionTrackpad.apk"
"$BT/aapt2" dump badging "$OUT/ZionTrackpad.apk" | sed -n '1,3p'
ls -lh "$OUT/ZionTrackpad.apk"
