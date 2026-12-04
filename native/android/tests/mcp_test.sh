#!/bin/bash
# Host JVM tests for the read-only MCP server and the /v1/phone REST mirror.
# No device, no Gradle, no network: the org.json jar is cached in tests/lib.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
JAR=$(ls /opt/homebrew/share/android-commandlinetools/platforms/android-*/android.jar 2>/dev/null | tail -1)
[ -n "$JAR" ] || { echo "android.jar not found"; exit 1; }

JSON="$HERE/lib/json-20240303.jar"
[ -f "$JSON" ] || { echo "org.json jar missing at $JSON"; exit 1; }
WANT=3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed
GOT=$(shasum -a 256 "$JSON" | awk '{print $1}')
[ "$GOT" = "$WANT" ] || { echo "org.json jar checksum mismatch"; exit 1; }

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT

# Recompile the pure core from source every run, exactly like inference_test.sh,
# so a stale build directory cannot make a source edit pass silently.
PURE="$ROOT/src/ai/onezion/phoneclip"
javac --release 17 -cp "$JSON:$JAR" -d "$T" \
  "$PURE/ModelEntry.java" "$PURE/ModelCatalog.java" "$PURE/NetPolicy.java" \
  "$PURE/OpenAIProtocol.java" "$PURE/ModelStore.java" "$PURE/ModelBackend.java" \
  "$PURE/InferenceStatus.java" "$PURE/Inference.java" "$PURE/ApiToken.java" \
  "$PURE/PhoneFiles.java" "$PURE/PhoneRules.java" "$PURE/PhoneAddresses.java" \
  "$PURE/McpHandler.java" "$PURE/LocalApi.java" \
  "$HERE/stubs/ai/onezion/phoneclip/Config.java" \
  "$HERE/stubs/ai/onezion/phoneclip/LitertLmBackend.java" \
  "$HERE/McpTest.java"

java -cp "$JSON:$JAR:$T" ai.onezion.phoneclip.McpTest
