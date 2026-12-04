#!/bin/bash
# Records exactly what PhoneClip asked adb to do. Never touches a real device.
echo "FAKE $*" >> "$FAKE_LOG"
if [ "${FAKE_BIG:-}" = "1" ]; then
  head -c 200000 /dev/zero | tr '\0' 'x'
  echo
fi
if [ "${1:-}" = "pair" ]; then
  read -r code || true
  echo "CODE $code" >> "$FAKE_LOG"
fi
echo "fake-adb ok: $*"
