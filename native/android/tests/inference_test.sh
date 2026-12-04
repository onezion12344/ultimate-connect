#!/bin/bash
# JVM tests for the on-device inference core. No device, no native library.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
JAR=$(ls /opt/homebrew/share/android-commandlinetools/platforms/android-*/android.jar 2>/dev/null | tail -1)
[ -n "$JAR" ] || { echo "android.jar not found"; exit 1; }

# android.jar's org.json is a runtime stub; the real jar must come first.
JSON="$HERE/lib/json-20240303.jar"
if [ ! -f "$JSON" ]; then
  mkdir -p "$HERE/lib"
  curl -sSL --max-time 60 -o "$JSON" \
    "https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar"
fi
WANT=3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed
GOT=$(shasum -a 256 "$JSON" | awk '{print $1}')
[ "$GOT" = "$WANT" ] || { echo "org.json jar checksum mismatch"; rm -f "$JSON"; exit 1; }

# Agents coordinating a shared build can set SKIP_BUILD=1; the compiled
# classes from the last build are enough for this host test.
if [ ! -f "$ROOT/build/PhoneClip.apk" ] && [ "${SKIP_BUILD:-0}" != "1" ]; then
  "$ROOT/build.sh" >/dev/null
fi

UPD=$(find "$ROOT/build/gradle/intermediates/javac" \
  -path "*/ai/onezion/phoneclip/Inference.class" | head -1)
[ -n "$UPD" ] || { echo "compiled app classes not found"; exit 1; }
CLASSES="${UPD%/ai/onezion/phoneclip/Inference.class}"

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT

# Recompile the inference core from source every run. Compiling only the test
# against build/ classes silently tested stale code after every source edit.
PURE="$ROOT/src/ai/onezion/phoneclip"
javac --release 17 -cp "$JSON:$JAR:$CLASSES" -d "$T" \
  "$PURE/ModelEntry.java" "$PURE/ModelCatalog.java" "$PURE/NetPolicy.java" \
  "$PURE/OpenAIProtocol.java" "$PURE/ModelStore.java" "$PURE/ModelBackend.java" \
  "$PURE/InferenceStatus.java" "$PURE/Inference.java" "$PURE/LocalApi.java" \
  "$HERE/InferenceTest.java"
java -cp "$JSON:$JAR:$T:$CLASSES" ai.onezion.phoneclip.InferenceTest
