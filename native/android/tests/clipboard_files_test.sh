#!/bin/bash
# Host-only regression for the clipboard download folder.
#
#   1. behavioural: ClipboardFiles.prune must protect every file of the batch
#      that was just published, keep only a bounded number of older files and
#      contain cleanup failures.
#   2. source guards: both Android call sites must build the shared content URI
#      with Uri.Builder (encoded path segment) instead of string concatenation.
#
# No device, no Gradle, no network, no android.jar.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
UI="$(dirname "$HERE")"
SRC="$UI/src/ai/onezion/phoneclip"

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT

rc=0

if ! javac --release 17 -d "$T" \
    "$SRC/ClipboardFiles.java" "$HERE/ClipboardFilesPruneTest.java"; then
  echo "FAIL  host test did not compile" >&2
  exit 1
fi
if ! java -cp "$T" ai.onezion.phoneclip.ClipboardFilesPruneTest; then
  rc=1
fi

echo
echo "source guards (shared content URI construction)"

g=0
gf=0
pass() { echo "PASS  $1"; g=$((g + 1)); }
fail() { echo "FAIL  $1" >&2; gf=$((gf + 1)); rc=1; }
expect_contains() {
  if grep -Fq -- "$2" "$1"; then pass "$3"; else fail "$3"; fi
}
expect_absent() {
  if grep -Fq -- "$2" "$1"; then fail "$3"; else pass "$3"; fi
}

SHARE="$SRC/ShareActivity.java"
SERVICE="$SRC/ClipService.java"

expect_contains "$SHARE" 'static Uri shareUri(String storedName)' \
  "ShareActivity declares the shared content-URI builder"
expect_contains "$SHARE" 'new Uri.Builder()' \
  "ShareActivity builds share URIs with Uri.Builder"
expect_contains "$SHARE" '.scheme("content")' \
  "share URI declares the content scheme"
expect_contains "$SHARE" '.authority(ClipProvider.AUTHORITY)' \
  "share URI uses the ClipProvider authority"
expect_contains "$SHARE" '.appendPath("share")' \
  "share URI appends the share folder as a path segment"
expect_contains "$SERVICE" 'ShareActivity.shareUri(dst.getName())' \
  "remote Mac files use the encoded share URI builder"
expect_absent "$SHARE" '"/share/"' \
  "ShareActivity no longer concatenates the share path"
expect_absent "$SERVICE" '"/share/"' \
  "ClipService no longer concatenates the share path"

echo
echo "$((g + gf)) source-guard checks, $g passed, $gf failed"
exit "$rc"
