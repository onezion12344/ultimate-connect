#!/bin/bash
# Deterministic host test for MouseEngine (no device, no android.jar).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
javac -encoding UTF-8 -d "$T" \
  "$HERE/../src/ai/onezion/trackpad/MouseEngine.java" \
  "$HERE/GestureTest.java"
java -cp "$T" ai.onezion.trackpad.GestureTest
