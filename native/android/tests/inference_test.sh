#!/bin/bash
# JVM tests for the on-device inference core. No device, no native library.
# Adapted for the src-overlay tree: the LiteRT backend and the real Config are
# replaced by host stubs (tests/stubs), so no Gradle build output is needed.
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

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT

# Recompile the inference core from source every run. Compiling only the test
# against build/ classes silently tested stale code after every source edit.
PURE="$ROOT/src/ai/onezion/phoneclip"
javac --release 17 -cp "$JSON:$JAR" -d "$T" \
  "$PURE/ModelEntry.java" "$PURE/ModelCatalog.java" "$PURE/NetPolicy.java" \
  "$PURE/OpenAIProtocol.java" "$PURE/ModelStore.java" "$PURE/ModelBackend.java" \
  "$PURE/InferenceStatus.java" "$PURE/Inference.java" "$PURE/LocalApi.java" \
  "$PURE/McpHandler.java" "$PURE/ApiToken.java" "$PURE/PhoneFiles.java" \
  "$HERE/stubs/ai/onezion/phoneclip/Config.java" \
  "$HERE/stubs/ai/onezion/phoneclip/LitertLmBackend.java" \
  "$HERE/InferenceTest.java"
java -cp "$JSON:$JAR:$T" ai.onezion.phoneclip.InferenceTest
