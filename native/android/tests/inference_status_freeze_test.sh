#!/bin/bash
# Host-only regression: Inference.status() must not block behind a model load.
# Recompiles the inference core from this tree every run; no device, no Gradle,
# no downloads. Android-facing dependencies come from the cached android.jar and
# this tree's last isolated build output.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
UI="$(dirname "$HERE")"

JAR=$(ls /opt/homebrew/share/android-commandlinetools/platforms/android-*/android.jar 2>/dev/null | tail -1)
[ -n "$JAR" ] || { echo "android.jar not found"; exit 1; }

CLASSES=$(find "$UI/build/gradle/intermediates/javac" \
  -type d -path '*compileReleaseJavaWithJavac/classes' | head -1)
[ -n "$CLASSES" ] || {
  echo "compiled dependency classes not found; run the isolated build first"
  exit 1
}

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT

PURE="$UI/src/ai/onezion/phoneclip"
javac --release 17 -cp "$JAR:$CLASSES" -d "$T" \
  "$PURE/ModelEntry.java" "$PURE/ModelCatalog.java" "$PURE/ModelBackend.java" \
  "$PURE/InferenceStatus.java" "$PURE/Inference.java" \
  "$HERE/InferenceStatusFreezeTest.java"

java -cp "$T:$JAR:$CLASSES" ai.onezion.phoneclip.InferenceStatusFreezeTest
