#!/bin/bash
# Pull the newest CI-built APK onto this Mac and hand the phone a download link.
#
# The APK is served by the phoneclip daemon at /v1/update/apk, so the phone can
# install it without touching the repo (which stays private).
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO=${PHONECLIP_REPO:-onezion12344/onezion-connect}
CFG="$HOME/Library/Application Support/PhoneClip/config.json"
DEST=${PHONECLIP_UPDATE_DIR:-"$HOME/Library/Application Support/PhoneClip/update"}

RUN=$(gh run list --repo "$REPO" --workflow apk.yml --limit 10 \
        --json databaseId,conclusion \
        --jq '[.[] | select(.conclusion=="success")][0].databaseId')
if [ -z "$RUN" ] || [ "$RUN" = "null" ]; then
  echo "no successful apk workflow run yet — push a branch or run: gh workflow run apk.yml --repo $REPO" >&2
  exit 1
fi

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
echo "==> downloading artifact from run $RUN"
gh run download "$RUN" --repo "$REPO" --name phoneclip-apk -D "$TMP"

mkdir -p "$DEST"
cp "$TMP/PhoneClip.apk" "$DEST/PhoneClip.apk"
cp "$TMP/PhoneClip.version" "$DEST/PhoneClip.version" 2>/dev/null || true

PORT=$(/usr/bin/python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["port"])' "$CFG")
TOKEN=$(/usr/bin/python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["token"])' "$CFG")
HOST=$(tailscale ip -4 2>/dev/null | head -1 || true)
[ -n "$HOST" ] || HOST=$(ipconfig getifaddr en0 2>/dev/null || true)
[ -n "$HOST" ] || HOST=127.0.0.1

VERSION=$(cat "$DEST/PhoneClip.version" 2>/dev/null || echo "?")
URL="http://$HOST:$PORT/v1/update/apk?token=$TOKEN"
SIZE=$(ls -lh "$DEST/PhoneClip.apk" | awk '{print $5}')

printf '%s' "$URL" | pbcopy
printf '==> OneZion Connect %s (%s) ready at %s\n' "$VERSION" "$SIZE" "$DEST/PhoneClip.apk"
printf '    link copied to the Mac clipboard: %s\n' "$URL"
printf '    the phone receives it on its next poll; tap it to download and install.\n'
