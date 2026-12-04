#!/bin/bash
# Bump version, build, and print the GitHub release command.
# Usage: ./release.sh 1.1.1
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
V=${1:?usage: ./release.sh 1.1.1}

CODE=$(/usr/bin/python3 - "$V" <<'PY'
import sys
p = (sys.argv[1].split(".") + ["0", "0"])[:3]
print(int(p[0]) * 10000 + int(p[1]) * 100 + int(p[2]))
PY
)

"$HERE/../mac/build-app.sh" >/dev/null

echo "==> protocol tests"
if ! /usr/bin/python3 "$HERE/tests/server_test.py"; then
  echo "protocol tests failed — release aborted (build.gradle untouched)"
  exit 1
fi


/usr/bin/python3 - "$HERE/build.gradle" "$V" "$CODE" <<'PY'
import re, sys
path, version, code = sys.argv[1], sys.argv[2], sys.argv[3]
s = open(path).read()
s = re.sub(r"versionCode \d+", f"versionCode {code}", s, count=1)
s = re.sub(r"versionName '[^']*'", f"versionName '{version}'", s, count=1)
open(path, "w").write(s)
PY

"$HERE/build.sh" "$HERE/build/PhoneClip.apk" >/dev/null

echo "==> logic tests"
if ! "$HERE/tests/logic_test.sh"; then
  echo "logic tests failed — do not publish this build"
  exit 1
fi
echo "==> exec allowlist tests"
if ! "$HERE/tests/exec_policy_test.sh"; then
  echo "exec allowlist tests failed — do not publish this build"
  exit 1
fi
DMG="$HERE/build/OneZion-Connect-$V.dmg"
rm -f "$DMG"
STAGE="$(mktemp -d)"
cp -R "$HERE/../mac/build/OneZion Connect.app" "$STAGE/"
ln -s /Applications "$STAGE/Applications"
hdiutil create -quiet -volname "OneZion Connect $V" -srcfolder "$STAGE" -ov -format UDZO "$DMG"
rm -rf "$STAGE"

echo "built $(ls -lh "$HERE/build/PhoneClip.apk" | awk '{print $5}') APK + $(ls -lh "$DMG" | awk '{print $5}') DMG for v$V (code $CODE)"

cat <<EOF

仓库里推好源码后，发布：

  gh release create v$V "$HERE/build/PhoneClip.apk" "$DMG" \\
    --repo onezion12344/onezion-connect \\
    --title "OneZion Connect $V" --notes "OneZion Connect $V"

手机端 24 小时内会自己弹更新通知，也可以在 App 里点 Check for updates。
EOF
