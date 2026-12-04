#!/bin/bash
# Talk to the local phoneclip daemon from the Mac.
#
#   tools/phone.sh devices                 list registered devices
#   tools/phone.sh exec id                 run one allowlisted argv on the phone
#   tools/phone.sh exec pm list packages -3
#   tools/phone.sh exec --timeout 20000 dumpsys battery
#   tools/phone.sh exec --dev phone-0a1b2c3d id
#   tools/phone.sh presence                owner presence of the newest online phone
#   tools/phone.sh presence --wait 60      block until the owner is done (idle), max 60 s
#   tools/phone.sh presence --dev phone-0a1b2c3d
#   tools/phone.sh raw /v1/ping            POST/GET any path (prints the body)
#
# Without --dev, exec/presence target the newest online phone in the registry
# (the daemon picks it); with --dev ID the request is for that device only.
#
# exec never hard-blocks on presence: if the owner is using the phone it prints
# a warning to stderr and runs anyway — waiting is the agent's choice, via
# `presence --wait`.
#
# The phone runs the argv with its own shell identity (Shizuku) and checks the
# same allowlist — see src/ai/onezion/phoneclip/ExecPolicy.java. Nothing here
# can widen it.
set -euo pipefail

CFG="$HOME/Library/Application Support/PhoneClip/config.json"
if [ ! -f "$CFG" ]; then
  echo "no config at $CFG — is the Mac app installed?" >&2
  exit 1
fi

read -r TOKEN PORT < <(python3 - "$CFG" <<'PY'
import json, sys
c = json.load(open(sys.argv[1]))
print(c["token"], c.get("port", 47411))
PY
)

BASE="http://127.0.0.1:$PORT"
AUTH=(-H "x-phoneclip-token: $TOKEN")

cmd=${1:-}
shift || true

case "$cmd" in
  devices)
    curl -sS "${AUTH[@]}" "$BASE/v1/devices"
    echo
    ;;
  presence)
    wait_s=0
    dev=""
    while [ $# -gt 0 ]; do
      case "$1" in
        --wait) wait_s=$2; shift 2 ;;
        --dev) dev=$2; shift 2 ;;
        *) echo "unknown option: $1" >&2; exit 2 ;;
      esac
    done
    python3 - "$BASE" "$TOKEN" "$wait_s" "$dev" <<'PY'
import json, sys, urllib.parse, urllib.request
base, token, wait, dev = sys.argv[1:5]
q = "?wait=" + urllib.parse.quote(str(wait))
if dev:
    q += "&dev=" + urllib.parse.quote(dev)
req = urllib.request.Request(base + "/v1/presence" + q,
                             headers={"x-phoneclip-token": token})
try:
    with urllib.request.urlopen(req, timeout=int(wait) + 30) as r:
        obj = json.loads(r.read().decode())
except Exception as e:
    print("presence: error (" + repr(e) + ")", file=sys.stderr)
    sys.exit(1)
since = obj.get("since") or 0
when = ""
if since:
    import datetime
    when = datetime.datetime.fromtimestamp(since).strftime("%Y-%m-%d %H:%M:%S")
print("presence: %s (since %s)" % (obj.get("state", "unknown"), when or "unknown"))
if obj.get("timed_out"):
    print("note: still %s after waiting %ss" % (obj.get("state"), wait), file=sys.stderr)
sys.exit(0 if obj.get("state") != "busy" or int(wait) == 0 else 3)
PY
    ;;
  exec)
    timeout_ms=15000
    dev=""
    while [ $# -gt 0 ]; do
      case "$1" in
        --timeout) timeout_ms=$2; shift 2 ;;
        --dev) dev=$2; shift 2 ;;
        *) break ;;
      esac
    done
    if [ $# -eq 0 ]; then
      echo "usage: tools/phone.sh exec [--timeout MS] [--dev ID] <argv...>" >&2
      exit 2
    fi
    # Non-blocking presence note: the choice to wait belongs to the agent.
    python3 - "$BASE" "$TOKEN" "$dev" <<'PY' >&2 || true
import json, sys, urllib.parse, urllib.request
base, token, dev = sys.argv[1:4]
q = "?wait=0"
if dev:
    q += "&dev=" + urllib.parse.quote(dev)
req = urllib.request.Request(base + "/v1/presence" + q,
                             headers={"x-phoneclip-token": token})
try:
    with urllib.request.urlopen(req, timeout=5) as r:
        obj = json.loads(r.read().decode())
    import datetime
    if obj.get("state") == "busy":
        since = obj.get("since") or 0
        when = datetime.datetime.fromtimestamp(since).strftime("%H:%M:%S") if since else "unknown"
        print("note: owner is using the phone (busy since %s)" % when, file=sys.stderr)
except Exception:
    pass  # presence is advisory; exec proceeds regardless
PY
    python3 - "$BASE" "$TOKEN" "$timeout_ms" "$dev" "$@" <<'PY'
import json, sys, urllib.parse, urllib.request
base, token, ms, dev, *argv = sys.argv[1:]
qs = "?dev=" + urllib.parse.quote(dev) if dev else ""
req = urllib.request.Request(
    base + "/v1/sidecar/exec" + qs,
    data=json.dumps({"argv": argv, "timeoutMs": int(ms)}).encode(),
    headers={"x-phoneclip-token": token, "Content-Type": "application/json"},
    method="POST")

try:
    with urllib.request.urlopen(req, timeout=int(ms) / 1000 + 30) as r:
        body = r.read().decode()
except urllib.error.HTTPError as e:
    body = e.read().decode()

try:
    obj = json.loads(body)
except ValueError:
    print(body)
    sys.exit(1)

print("ok:", obj.get("ok"), " code:", obj.get("code"))
if obj.get("out"):
    print(obj["out"], end="" if obj["out"].endswith("\n") else "\n")
if obj.get("err"):
    print("--- stderr ---", file=sys.stderr)
    print(obj["err"], end="" if obj["out"].endswith("\n") else "\n", file=sys.stderr)
if obj.get("error"):
    print("error:", obj["error"], file=sys.stderr)
sys.exit(0 if obj.get("ok") else 1)
PY
    ;;
  raw)
    path=${1:?usage: tools/phone.sh raw /v1/path}
    shift || true
    curl -sS "${AUTH[@]}" "$@" "$BASE$path"
    echo
    ;;
  *)
    sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'
    exit 2
    ;;
esac
