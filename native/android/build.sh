#!/bin/bash
# Build the OneZion Clip APK with Gradle and place it at build/PhoneClip.apk.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
OUT=${1:-"$HERE/build/PhoneClip.apk"}

if [ -z "${JAVA_HOME:-}" ]; then
  for jdk in "$HOME/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home" \
             /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home; do
    if [ -d "$jdk" ]; then export JAVA_HOME="$jdk"; break; fi
  done
fi
export ANDROID_HOME=${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}
export ANDROID_SDK_ROOT=${ANDROID_SDK_ROOT:-$ANDROID_HOME}

cd "$HERE"
rm -f "$OUT"
./gradlew assembleRelease --console=plain

APK=$(find "$HERE/build/gradle/outputs/apk/release" -name '*-release.apk' | head -1)
[ -n "$APK" ] || { echo "release APK not found"; exit 1; }
mkdir -p "$(dirname "$OUT")"
cp "$APK" "$OUT"
echo "==> built $OUT"
ls -la "$OUT"
