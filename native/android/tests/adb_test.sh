#!/bin/bash
# Verifies the argument shape and pairing stdin without a phone or a real adb.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
APP="$ROOT/../mac/build/OneZion Connect.app/Contents/MacOS/PhoneClip"
"$ROOT/../mac/build-app.sh" >/dev/null

LOG=$(mktemp -t pc-adb-log.XXXXXX)
FAKE=$(mktemp -t pc-adb-bin.XXXXXX)
cp "$HERE/fake-adb.sh" "$FAKE"
chmod +x "$FAKE"
trap 'rm -f "$LOG" "$FAKE"' EXIT

OUT=$(mktemp -t pc-adb-out.XXXXXX)
trap 'rm -f "$LOG" "$FAKE" "$OUT"' EXIT

FAKE_LOG="$LOG" PHONECLIP_ADB="$FAKE" "$APP" --adb-test 100.64.0.10 41234 37123 123456 >"$OUT" 2>&1 &
PID=$!
for _ in $(seq 1 450); do
  kill -0 "$PID" 2>/dev/null || break
  sleep 0.1
done
if kill -0 "$PID" 2>/dev/null; then
  echo "FAIL  --adb-test did not exit within 45s (not implemented?)"
  kill "$PID" 2>/dev/null || true
  exit 1
fi
wait "$PID" || { echo "FAIL  --adb-test exited non-zero"; cat "$OUT"; cat "$LOG"; exit 1; }

grep -q "^PAIR 0 " "$OUT" || { echo "FAIL  PAIR line"; cat "$OUT"; exit 1; }
grep -q "^CONNECT 0 " "$OUT" || { echo "FAIL  CONNECT line"; cat "$OUT"; exit 1; }
PAIR_LINE=$(grep -n "^PAIR 0 " "$OUT" | cut -d: -f1)
CONNECT_LINE=$(grep -n "^CONNECT 0 " "$OUT" | cut -d: -f1)
[ "$PAIR_LINE" -lt "$CONNECT_LINE" ] || { echo "FAIL  pair before connect"; cat "$OUT"; exit 1; }

grep -q "FAKE pair 100.64.0.10:37123" "$LOG" || { echo "FAIL  pair args"; cat "$LOG"; exit 1; }
grep -q "CODE 123456" "$LOG" || { echo "FAIL  pairing code not on stdin"; cat "$LOG"; exit 1; }
grep -q "FAKE connect 100.64.0.10:41234" "$LOG" || { echo "FAIL  connect args"; cat "$LOG"; exit 1; }
! grep -q "FAKE pair .*123456" "$LOG" || { echo "FAIL  pairing code leaked into argv"; cat "$LOG"; exit 1; }

BIG=$(mktemp -t pc-adb-big.XXXXXX)
if ! FAKE_BIG=1 FAKE_LOG="$LOG" PHONECLIP_ADB="$FAKE" \
    "$APP" --adb-test 100.64.0.10 41234 37123 123456 >"$BIG" 2>&1; then
  echo "FAIL  large adb output"
  head -c 400 "$BIG"
  rm -f "$BIG"
  exit 1
fi
grep -q "PAIR 0" "$BIG" || {
  echo "FAIL  large adb output reported pair failure"
  tail -c 400 "$BIG"
  exit 1
}
grep -q "CONNECT 0" "$BIG" || {
  echo "FAIL  large adb output reported failure"
  tail -c 400 "$BIG"
  rm -f "$BIG"
  exit 1
}
rm -f "$BIG"
echo "adb_test: 4/4 passed"
