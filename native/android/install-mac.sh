#!/bin/bash
# Install the native OneZion Connect menu bar app + its login agent.
#   ./install-mac.sh            build and install
#   ./install-mac.sh uninstall  remove app + login agent (config kept)
#   ./install-mac.sh status     show agent state and config
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
APP="/Applications/OneZion Connect.app"
LEGACY_APP=/Applications/PhoneClip.app
LABEL=ai.onezion.phoneclip.mac
PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
CONFIG="$HOME/Library/Application Support/PhoneClip/config.json"

case "${1:-install}" in
  uninstall)
    launchctl bootout "gui/$(id -u)/$LABEL" 2>/dev/null || true
    rm -f "$PLIST"
    pkill -f "Contents/MacOS/PhoneClip" 2>/dev/null || true
    rm -rf "$APP" "$LEGACY_APP"
    echo "removed $APP (config kept in ~/Library/Application Support/PhoneClip)"
    exit 0
    ;;
  status)
    launchctl print "gui/$(id -u)/$LABEL" 2>/dev/null | head -10 || echo "(agent not loaded)"
    [ -f "$CONFIG" ] && cat "$CONFIG"
    exit 0
    ;;
esac

"$HERE/../mac/build-app.sh"

if [ "${SKIP_TESTS:-0}" != "1" ]; then
  echo "==> protocol tests"
  if ! /usr/bin/python3 "$HERE/tests/server_test.py"; then
    echo "protocol tests failed — install aborted (use SKIP_TESTS=1 to bypass)"
    exit 1
  fi
fi

# The transaction helper validates signatures and the plist->executable
# mapping, stages beside the destination, stops only this label, swaps both
# bundle and plist atomically, then runs the reviewed bounded rollout with a
# running-PID requirement and two authenticated loopback health checks. Any
# failure after the swap restores the previous app/plist and restarts it.
echo "==> installing to $APP"
# The rename moved the bundle from /Applications/PhoneClip.app to
# /Applications/OneZion Connect.app. Adopt the old plist only when it is the
# known legacy one; any other mismatch still stops the installer.
ADOPT_FLAG=""
if [ -f "$PLIST" ] && plutil -p "$PLIST" 2>/dev/null \
    | grep -q '"/Applications/PhoneClip.app/Contents/MacOS/PhoneClip"'; then
  ADOPT_FLAG="--adopt-plist"
fi
/usr/bin/python3 "$HERE/tools/mac_install_transaction.py" install \
  --source "$HERE/../mac/build/OneZion Connect.app" \
  --dest "$APP" \
  --label "$LABEL" \
  --plist "$PLIST" \
  --config "$CONFIG" \
  $ADOPT_FLAG \
  --rollout-helper "$HERE/tools/launchd_rollout.py"

# Rename migration: the app bundle is now "OneZion Connect.app". Remove the
# legacy copy only after the new bundle passed the rollout, so a failed install
# leaves the previous app in place.
if [ -d "$LEGACY_APP" ]; then
  pkill -f "/Applications/PhoneClip.app/Contents/MacOS/PhoneClip" 2>/dev/null || true
  rm -rf "$LEGACY_APP"
  echo "==> removed legacy PhoneClip.app"
fi

PORT=$(/usr/bin/python3 -c '
import json, os
print(json.load(open(os.path.expanduser("~/Library/Application Support/PhoneClip/config.json")))["port"])
')
LAN=$(ipconfig getifaddr en0 2>/dev/null || true)
TS=$(/usr/local/bin/tailscale ip -4 2>/dev/null | head -1 || true)

echo
echo "OneZion Connect.app is running in the menu bar."
echo "  Tailscale  http://${TS:-<none>}:$PORT"
echo "  LAN        http://${LAN:-<none>}:$PORT"
echo "  token      stored in ~/Library/Application Support/PhoneClip/config.json (not printed)"
echo
echo "The same URL + token go into the Android app."
