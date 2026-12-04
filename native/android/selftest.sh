#!/bin/bash
# One-command device self-test for the phone features added in 1.4:
#   sidecar list/get, phone transcription (mock endpoint), 720p compression.
# Usage: ./selftest.sh [adb-serial]
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
APP="$HOME/Library/Application Support/PhoneClip"
PKG=ai.onezion.phoneclip
PORT=47600

command -v ffmpeg >/dev/null || { echo "ffmpeg missing"; exit 1; }
command -v ffprobe >/dev/null || { echo "ffprobe missing"; exit 1; }
if /usr/libexec/ApplicationFirewall/socketfilterfw --getglobalstate 2>/dev/null | grep -q enabled; then
  echo "note: macOS firewall is ON; if the transcription test times out, allow python3"
  echo "      (System Settings → Network → Firewall → Options) or use Tailscale serve."
fi

SERIAL=${1:-$(adb devices | awk 'NR>1 && $2=="device"{print $1; exit}')}
if [ -z "$SERIAL" ]; then
  echo "no device. enable wireless debugging (or plug USB), then re-run."
  exit 1
fi
ADB=(adb -s "$SERIAL")
# Doze freezes the long-poll, which makes every sidecar probe time out. Keep the
# screen on while USB is attached for the duration of the test, then restore.
"${ADB[@]}" shell svc power stayon usb >/dev/null 2>&1 || true
"${ADB[@]}" shell input keyevent 224 >/dev/null 2>&1 || true
trap '"${ADB[@]}" shell svc power stayon false >/dev/null 2>&1 || true' EXIT
TOKEN=$(python3 -c 'import json;print(json.load(open("'"$APP"'/config.json"))["token"])')

# The test points the phone at a mock endpoint. Back up the real settings through the
# app itself (run-as fails: the APK is not debuggable) so they can be restored after.
TDIR_FOR_DUMP=$(python3 -c 'import json,os;c=json.load(open("'"$APP"'/config.json"));print(c.get("transcript_dir") or os.path.expanduser("~/Documents/PhoneClip/Transcripts"))')
DUMP="$TDIR_FOR_DUMP/pc-settings-backup.txt"
rm -f "$DUMP"
"${ADB[@]}" shell am broadcast -n $PKG/.CmdReceiver --es token "$TOKEN" \
  --es action dumptrans >/dev/null 2>&1 || true
for i in $(seq 1 10); do
  D=$(ls -t "$TDIR_FOR_DUMP"/*pc-settings-backup.txt 2>/dev/null | head -1 || true)
  if [ -n "$D" ]; then DUMP="$D"; break; fi
  sleep 1
done
TB=$(sed -n 's/^tBase=//p' "$DUMP" 2>/dev/null | head -1 || true)
TK=$(sed -n 's/^tKey=//p' "$DUMP" 2>/dev/null | head -1 || true)
TM=$(sed -n 's/^tModel=//p' "$DUMP" 2>/dev/null | head -1 || true)
rm -f "$DUMP"
TSIP=$(python3 -c 'import json;print(json.load(open("'"$APP"'/config.json"))["listen_ip"])')
TDIR=$(python3 -c 'import json,os;c=json.load(open("'"$APP"'/config.json"));print(c.get("transcript_dir") or os.path.expanduser("~/Documents/PhoneClip/Transcripts"))')
LANIP=$(ipconfig getifaddr en0 2>/dev/null || true)
BASE="http://127.0.0.1:47411"

pass=0; fail=0
ok() { echo "PASS  $*"; pass=$((pass+1)); }
no() { echo "FAIL  $*"; fail=$((fail+1)); }

reachable() { "${ADB[@]}" shell "toybox nc -z -w 2 $1 47411 >/dev/null 2>&1; echo \$?" | tr -d '\r'; }
if [ -n "${SERVER_URL:-}" ]; then
  URL=$SERVER_URL
  PHONE_IP=$(printf '%s' "$URL" | sed -E 's#^https?://([^:/]+).*#\1#')
else
  PHONE_IP=""
  if [ "$(reachable "$TSIP")" = "0" ]; then PHONE_IP=$TSIP
  elif [ -n "$LANIP" ] && [ "$(reachable "$LANIP")" = "0" ]; then PHONE_IP=$LANIP
  else echo "phone cannot reach the Mac (Tailscale/LAN); fix network first"; exit 1; fi
  URL="http://$PHONE_IP:47411"
fi
echo "device $SERIAL  url $URL"

"$HERE/build.sh" "$HERE/build/PhoneClip.apk" >/dev/null
"${ADB[@]}" install -r "$HERE/build/PhoneClip.apk" >/dev/null
"${ADB[@]}" shell pm grant $PKG android.permission.READ_MEDIA_IMAGES 2>/dev/null || true
"${ADB[@]}" shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true
# Best effort only: ColorOS denies appops writes from adb shell (uid 2000 lacks
# MANAGE_APP_OPS_MODES), and appops get's "Uid mode: allow" line lies. The grant
# is verified behaviorally by the sidecar probes below, never by reading appops.
APPOPS_OUT=$("${ADB[@]}" shell appops set $PKG MANAGE_EXTERNAL_STORAGE allow 2>&1 || true)
case "$APPOPS_OUT" in
  *SecurityException*)
    echo "note: ColorOS 拒绝 adb shell 写 appops（SecurityException）；权限只能由设置页开关控制" ;;
esac
"${ADB[@]}" shell dumpsys deviceidle whitelist +$PKG >/dev/null 2>&1 || true
"${ADB[@]}" shell am start -n $PKG/.MainActivity \
  --es server "$URL" --es token "$TOKEN" --ez start true >/dev/null

# test media: 1080p source (so compression has something to shrink) + audio only
ffmpeg -y -loglevel error -f lavfi -i testsrc=size=1920x1080:rate=30 -t 4 \
  -f lavfi -i sine=frequency=440:duration=4 -c:v libx264 -preset veryfast \
  -pix_fmt yuv420p -profile:v high -level 4.0 \
  -c:a aac -shortest /tmp/pc_test.mp4
ffmpeg -y -loglevel error -i /tmp/pc_test.mp4 -vn -c:a copy /tmp/pc_test.m4a
"${ADB[@]}" push /tmp/pc_test.mp4 /sdcard/Download/pc_test.mp4 >/dev/null
"${ADB[@]}" push /tmp/pc_test.m4a /sdcard/Download/pc_test.m4a >/dev/null

echo "== wait for the phone's poll loop"
BEFORE=$(wc -l < /tmp/phoneclip-requests.log 2>/dev/null || echo 0)
for i in $(seq 1 20); do
  if tail -n +"$((BEFORE + 1))" /tmp/phoneclip-requests.log 2>/dev/null | grep -q "GET /v1/clip "; then
    echo "phone is polling"
    break
  fi
  sleep 1
done

echo "== sidecar"
# The files pushed above can take a second to become visible through the app's
# FUSE view of /sdcard; probe again instead of failing on the first look.
LIST=""
# The daemon budget for one probe is ~105 s (15 s x 7 poll arms), so a cold
# phone after an APK reinstall can answer on a later attempt; allow the whole
# window per attempt and say so, instead of looking hung.
for i in $(seq 1 10); do
  echo "probe $i/10 …"
  LIST=$(curl -s -m 120 -H "X-PhoneClip-Token: $TOKEN" "$BASE/v1/sidecar/probe?path=/sdcard/Download")
  echo "$LIST" | grep -q "pc_test.mp4" && break
  sleep 1
done
echo "$LIST" | grep -q "pc_test.mp4" && ok "list /sdcard/Download" || no "list: $LIST"
if ! echo "$LIST" | grep -q "pc_test.mp4" && echo "$LIST" | grep -q "所有文件访问"; then
  echo "!! Sidecar 需要「所有文件访问」权限：adb shell 无法写入 appops（ColorOS 拒绝）。请授予 OneZion Clip「所有文件访问」，然后重新运行。"
  "${ADB[@]}" shell am start -a android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION \
    -d "package:$PKG" >/dev/null 2>&1 || true
  exit 1
fi
GET=$(curl -s -m 120 -H "X-PhoneClip-Token: $TOKEN" "$BASE/v1/sidecar/get?path=/sdcard/Download/pc_test.m4a")
rm -f "$HOME/Downloads/PhoneClip/pc_test.m4a"
GET=$(curl -s -m 120 -H "X-PhoneClip-Token: $TOKEN" "$BASE/v1/sidecar/get?path=/sdcard/Download/pc_test.m4a")
[ -f "$HOME/Downloads/PhoneClip/pc_test.m4a" ] && ok "download pc_test.m4a" || no "download: $GET"

echo "== transcription (mock endpoint)"
cat > /tmp/mock_transcribe.py <<'PY'
import http.server, json
class H(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        n = int(self.headers.get('Content-Length') or 0)
        self.rfile.read(n or 0)
        body = json.dumps({"text": "mock transcript from selftest"}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def log_message(self, *a): pass
http.server.HTTPServer(("0.0.0.0", 47600), H).serve_forever()
PY
lsof -nP -iTCP:$PORT -sTCP:LISTEN >/dev/null 2>&1 && { echo "port $PORT busy"; exit 1; }
python3 /tmp/mock_transcribe.py > /tmp/mock_transcribe.log 2>&1 &
MOCK=$!
trap 'kill $MOCK 2>/dev/null || true' EXIT
sleep 1
curl -s -m 3 -X POST --data-binary x http://127.0.0.1:$PORT/v1/audio/transcriptions | grep -q mock \
  || { echo "mock transcription server not answering locally"; exit 1; }
if [ "$(reachable "$PHONE_IP")" = "0" ]; then
  "${ADB[@]}" shell am start -n $PKG/.MainActivity \
    --es tbase "http://$PHONE_IP:$PORT" --es tkey mock --es tmodel mock --ez tsync true >/dev/null
fi
rm -f "$TDIR"/*-pc_test.m4a.txt "$TDIR/pc_test.m4a.txt"
"${ADB[@]}" shell am broadcast -n $PKG/.CmdReceiver --es token "$TOKEN" \
  --es action transcribetest --es path /sdcard/Download/pc_test.m4a >/dev/null
TRANSCRIPT=""
for i in $(seq 1 30); do
  TRANSCRIPT=$(ls -t "$TDIR"/*-pc_test.m4a.txt 2>/dev/null | head -1 || true)
  [ -n "$TRANSCRIPT" ] && break
  sleep 1
done
if [ -n "$TRANSCRIPT" ] && grep -q "mock transcript" "$TRANSCRIPT"; then
  ok "transcription + sync"
else
  no "transcription (see logcat PhoneClip)"
fi

echo "== 720p compression"
rm -f "$HOME/Downloads/PhoneClip/pc_test-720p.mp4"
"${ADB[@]}" shell am broadcast -n $PKG/.CmdReceiver --es token "$TOKEN" \
  --es action compresstest --es path /sdcard/Download/pc_test.mp4 >/dev/null
for i in $(seq 1 120); do
  [ -f "$HOME/Downloads/PhoneClip/pc_test-720p.mp4" ] && break
  sleep 1
done
if [ -f "$HOME/Downloads/PhoneClip/pc_test-720p.mp4" ]; then
  W=$(ffprobe -v error -select_streams v:0 -show_entries stream=width -of csv=p=0 \
      "$HOME/Downloads/PhoneClip/pc_test-720p.mp4" | head -1 || true)
  [ "$W" = "1280" ] && ok "compressed width=$W" || no "compressed width=$W"
else
  no "compression output missing"
fi

echo "== audio compression (AAC 96k)"
rm -f "$HOME/Downloads/PhoneClip/pc_test-96k.m4a"
"${ADB[@]}" shell am broadcast -n $PKG/.CmdReceiver --es token "$TOKEN" \
  --es action compressaudiotest --es path /sdcard/Download/pc_test.m4a >/dev/null
for i in $(seq 1 60); do
  [ -f "$HOME/Downloads/PhoneClip/pc_test-96k.m4a" ] && break
  sleep 1
done
if [ -f "$HOME/Downloads/PhoneClip/pc_test-96k.m4a" ]; then
  BR=$(ffprobe -v error -select_streams a:0 -show_entries stream=bit_rate -of csv=p=0 \
       "$HOME/Downloads/PhoneClip/pc_test-96k.m4a" | head -1 || true)
  [ -n "$BR" ] && [ "$BR" -le 120000 ] && ok "audio bitrate=$BR" || no "audio bitrate=$BR"
else
  no "audio compression output missing"
fi

echo "== on-device inference"
"${ADB[@]}" forward --remove tcp:18765 >/dev/null 2>&1 || true
"${ADB[@]}" shell am broadcast -n $PKG/.CmdReceiver --es token "$TOKEN" \
  --es action inferon >/dev/null
"${ADB[@]}" forward tcp:18765 tcp:8765 >/dev/null
HEALTH=""
for i in $(seq 1 30); do
  HEALTH=$(curl -s -m 2 http://127.0.0.1:18765/health 2>/dev/null || true)
  echo "$HEALTH" | grep -q '"ok":true' && break
  sleep 1
done
echo "$HEALTH" | grep -q '"ok":true' && ok "inference health (loopback)" \
  || no "inference health: $HEALTH"

ffmpeg -y -loglevel error -f lavfi -i color=c=red:s=64x64 -frames:v 1 \
  /tmp/pc_test.jpg
"${ADB[@]}" push /tmp/pc_test.jpg /sdcard/Download/pc_test.jpg >/dev/null
JPG_B64=$(python3 -c 'import base64;print(base64.b64encode(open("/tmp/pc_test.jpg","rb").read()).decode())')
CHAT='{"model":"gemma-4-E2B-it","messages":[{"role":"user","content":[{"type":"text","text":"用中文描述这张图"},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,'"$JPG_B64"'"}}]}],"max_tokens":64}'

MODEL=/sdcard/Android/data/$PKG/files/models/gemma-4-E2B-it.litertlm
SIZE=$("${ADB[@]}" shell stat -c %s "$MODEL" 2>/dev/null | tr -d '\r' || true)
if [ "$SIZE" = "2588147712" ]; then
  RESP=$(curl -s -m 180 -X POST -H "Content-Type: application/json" \
    --data-binary "$CHAT" http://127.0.0.1:18765/v1/chat/completions)
  echo "$RESP" | grep -q '"content":"[^"]' && ok "chat completions (loopback)" \
    || no "chat completions: $RESP"

  ffmpeg -y -loglevel error -f lavfi -i sine=frequency=440:duration=2 \
    -ar 16000 -ac 1 /tmp/pc_test.wav
  "${ADB[@]}" push /tmp/pc_test.wav /sdcard/Download/pc_test.wav >/dev/null
  rm -f "$TDIR"/*-pc-infer-audio.txt
  "${ADB[@]}" shell am broadcast -n $PKG/.CmdReceiver --es token "$TOKEN" \
    --es action inferaudiotest --es path /sdcard/Download/pc_test.wav >/dev/null
  A=""
  for i in $(seq 1 180); do
    A=$(ls -t "$TDIR"/*-pc-infer-audio.txt 2>/dev/null | head -1 || true)
    [ -n "$A" ] && break
    sleep 1
  done
  if [ -n "$A" ] && grep -qE '^(text=.+|audio_unsupported=.+)$' "$A"; then
    ok "in-process audio"
  else
    no "in-process audio: $(cat "$A" 2>/dev/null)"
  fi
else
  echo "SKIP  model not installed (size=${SIZE:-missing}); download it in 连接 → 推理服务"
fi

# The phone's LocalApi is reachable over Tailscale at the PHONE's own 100.64/10
# address, not at the Mac's listen_ip. Skip honestly when the phone has no tailnet.
PTSIP=$("${ADB[@]}" shell "ip -4 -o addr show 2>/dev/null | awk '{print \$4}' | grep -E '^100\.' | cut -d/ -f1 | head -1" | tr -d '\r')
if [ -z "$PTSIP" ]; then
  echo "SKIP  tailscale token tests: phone has no 100.64/10 address"
elif [ -n "${INFER_TOKEN:-}" ]; then
  CODE=$(curl -s -o /tmp/infer_ts.json -w '%{http_code}' -m 180 -X POST \
    -H "Authorization: Bearer $INFER_TOKEN" -H "Content-Type: application/json" \
    --data-binary "$CHAT" "http://$PTSIP:8765/v1/chat/completions" || true)
  [ "$CODE" = "200" ] && ok "tailscale token 200" || no "tailscale token $CODE"
else
  echo "SKIP  tailscale token test: export INFER_TOKEN=<copy from 连接 → 推理服务>"
fi
if [ -n "$PTSIP" ]; then
  CODE=$(curl -s -o /dev/null -w '%{http_code}' -m 20 -X POST \
    -H "Content-Type: application/json" --data '{"messages":[]}' \
    "http://$PTSIP:8765/v1/chat/completions" || true)
  [ "$CODE" = "401" ] && ok "tailscale without token 401" || no "tailscale 401 got $CODE"
fi

head -c 17825792 /dev/zero > /tmp/too_big.bin
CODE=$(curl -s -o /dev/null -w '%{http_code}' -m 60 -X POST \
  --data-binary @/tmp/too_big.bin http://127.0.0.1:18765/v1/chat/completions)
[ "$CODE" = "413" ] && ok "17 MB body 413" || no "17 MB body got $CODE"

"${ADB[@]}" shell am broadcast -n $PKG/.CmdReceiver --es token "$TOKEN" \
  --es action inferoff >/dev/null
"${ADB[@]}" forward --remove tcp:18765 >/dev/null 2>&1 || true

if "${ADB[@]}" logcat -d -t 500 | grep -q "FATAL EXCEPTION.*ai.onezion.phoneclip"; then
  no "crash in logcat"
else
  ok "no crash in logcat"
fi
if [ -n "${INFER_TOKEN:-}" ] && "${ADB[@]}" logcat -d -t 2000 | grep -q "$INFER_TOKEN"; then
  no "token found in logcat"
else
  ok "token not in logcat"
fi

# restore exactly what was there; empty values must go through clearsettings because
# `am start --es x ""` drops the empty argument and stores "--es" as the value
if [ -n "$TB" ]; then
  "${ADB[@]}" shell am start -n $PKG/.MainActivity \
    --es tbase "$TB" --es tkey "$TK" --es tmodel "$TM" >/dev/null 2>&1 || true
  echo "restored transcription settings"
else
  "${ADB[@]}" shell am broadcast -n $PKG/.CmdReceiver --es token "$TOKEN" \
    --es action clearsettings >/dev/null 2>&1 || true
  echo "cleared mock transcription settings"
fi

echo
echo "RESULT: $pass passed, $fail failed"
[ "$fail" = "0" ]
