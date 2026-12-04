#!/bin/bash
# Host tests for the wiki feed writer (native/mac/Sources/WikiFeed.swift).
# Compiles the file plus a tiny harness with swiftc only — no Mac app build, no
# phone, no network, and no real ~/Library/Application Support directory.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
SRC="$ROOT/../mac/Sources/WikiFeed.swift"
[ -f "$SRC" ] || { echo "FAIL  missing $SRC"; exit 1; }

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT

cat > "$T/main.swift" <<'SWIFT'
import Foundation

let dir = CommandLine.arguments.count > 1
    ? CommandLine.arguments[1]
    : NSTemporaryDirectory() + "/wiki-feed-" + UUID().uuidString
exit(WikiFeed.selftest(dir: dir) ? 0 : 1)
SWIFT

if ! swiftc -O -o "$T/wiki_feed_test" "$SRC" "$T/main.swift" 2>"$T/compile.log"; then
  echo "FAIL  swiftc could not compile WikiFeed.swift + harness"
  cat "$T/compile.log"
  exit 1
fi

if ! "$T/wiki_feed_test" "$T/work" >"$T/out.log" 2>&1; then
  cat "$T/out.log"
  echo "FAIL  wiki feed host tests"
  exit 1
fi
cat "$T/out.log"
grep -q '^wiki_feed_test: 20/20 passed$' "$T/out.log" || {
  echo "FAIL  wiki_feed_test banner missing or count changed"
  exit 1
}
