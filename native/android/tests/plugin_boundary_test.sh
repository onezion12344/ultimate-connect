#!/bin/bash
# Baseline dependency/entry-point guard for the ScreenTime host<->plugin split.
#
# Static source scan only: reads src/**, AndroidManifest.xml and res/xml/.
# It never installs the app, touches a device/ADB, takes a screenshot, or
# reads runtime config/tokens.
#
# Invariants (the known edges were captured 2026-12-03 from actual refs):
#   host -> plugin : facade ScreenTimePlugin only. Any interior ScreenTime*
#                    reference in host code must be an explicit known-debt edge.
#   plugin -> host : only the explicit known edges below (Config, Devices,
#                    CaptureNowActivity, and one SecureProbeActivity literal).
#   manifest       : plugin entry points are exactly the known four, and the
#                    accessibility/tile services keep their binder permissions
#                    and the @xml/screentime_accessibility config.
#
# This is a baseline guard, not a claim that the split is clean. The listed
# debt is what the next extraction must remove. Set PHONECLIP_ROOT to scan a
# different tree (the built-in synthetic fixtures use this).
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="${PHONECLIP_ROOT:-$(dirname "$HERE")}"

if ! command -v python3 >/dev/null 2>&1; then
    echo "FAIL  python3 is required for the boundary scan" >&2
    exit 1
fi

run_check() {
    local root="$1" label="$2"
    python3 -I - "$root" "$label" <<'PY'
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

root = Path(sys.argv[1])
label = sys.argv[2]
pkgdir = root / "src" / "ai" / "onezion" / "phoneclip"
manifest_path = root / "AndroidManifest.xml"

passed = 0
failed = 0

FACADE = "ScreenTimePlugin"

# Host -> interior plugin classes that exist today. Each tuple is a deliberate
# known-debt edge: the next extraction must route these through the facade or
# a PluginHost seam rather than grow this table.
HOST_DEBT = {
    ("CaptureNowActivity.java", "ScreenTimeAccessibilityService"):
        "one-shot ACTION_CAPTURE_NOW broadcast entry point",
    ("Devices.java", "ScreenTimeUsage"):
        "usage-tier access status in the device payload",
    ("MainActivity.java", "ScreenTimeUsage"):
        "usage access status and Settings intent",
    ("MainActivity.java", "ScreenTimeConsent"):
        "versioned screenshot-consent constant",
    ("MainActivity.java", "ScreenTimeLogic"):
        "report formatting and today()",
    ("MainActivity.java", "ScreenTimeActivity"):
        "opens the plugin settings Activity",
}

# Plugin -> host classes that exist today (file, host class).
PLUGIN_HOST = {
    ("ScreenTimeAccessibilityService.java", "Config"),
    ("ScreenTimeActivity.java", "Config"),
    ("ScreenTimeActivity.java", "Devices"),
    ("ScreenTimeCaptureTileService.java", "CaptureNowActivity"),
    ("ScreenTimePlugin.java", "Config"),
    ("ScreenTimePlugin.java", "Devices"),
}

# Plugin code that names a host component in a string literal (reflection /
# intent-by-name style coupling).
PLUGIN_HOST_LITERALS = {
    ("ScreenTimeAccessibilityService.java", "SecureProbeActivity"):
        "capture-exclusion marker for the synthetic FLAG_SECURE surface",
}

# Entry points declared in AndroidManifest.xml for this plugin today.
MANIFEST_DEBT = {
    "ScreenTimeActivity",
    "CaptureNowActivity",
    "ScreenTimeCaptureTileService",
    "ScreenTimeAccessibilityService",
}

COMPONENT_SUFFIXES = ("Activity", "Service", "Receiver", "Provider", "TileService")
ANDROID = "{http://schemas.android.com/apk/res/android}"

def check(name, ok, detail=""):
    global passed, failed
    if ok:
        passed += 1
        print(f"PASS  {name}")
    else:
        failed += 1
        print(f"FAIL  {name}" + (f" -- {detail}" if detail else ""))

def debt(edge, why):
    print(f"DEBT  {edge} ({why})")

def warn(msg):
    print(f"WARN  {msg}")

def structural(msg):
    print(f"ERROR {msg}")
    print("RESULT: structural error (no pass/fail verdict)")
    sys.exit(2)

def strip_comments(src):
    """Return Java source with // and /* */ comments removed, strings kept."""
    out = []
    i = 0
    n = len(src)
    state = "code"
    while i < n:
        c = src[i]
        two = src[i:i + 2]
        if state == "code":
            if two == "//":
                state = "line"
                i += 2
            elif two == "/*":
                state = "block"
                i += 2
            elif src[i:i + 3] == '"""':
                state = "text"
                i += 3
            elif c == '"':
                out.append(c)
                state = "str"
                i += 1
            elif c == "'":
                out.append(c)
                state = "chr"
                i += 1
            else:
                out.append(c)
                i += 1
        elif state == "line":
            if c == "\n":
                out.append(c)
                state = "code"
            i += 1
        elif state == "block":
            if two == "*/":
                state = "code"
                i += 2
            else:
                i += 1
        elif state == "text":
            if src[i:i + 3] == '"""':
                state = "code"
                i += 3
            else:
                i += 1
        elif state == "str":
            out.append(c)
            if c == "\\" and i + 1 < n:
                out.append(src[i + 1])
                i += 2
            elif c == '"':
                state = "code"
                i += 1
            else:
                i += 1
        else:  # chr
            out.append(c)
            if c == "\\" and i + 1 < n:
                out.append(src[i + 1])
                i += 2
            elif c == "'":
                state = "code"
                i += 1
            else:
                i += 1
    return "".join(out)

def strip_strings(code):
    """Blank out string/char/text-block contents but keep line structure."""
    out = []
    i = 0
    n = len(code)
    state = "code"
    while i < n:
        c = code[i]
        if state == "code":
            if code[i:i + 3] == '"""':
                state = "text"
                i += 3
            elif c == '"':
                state = "str"
                i += 1
            elif c == "'":
                state = "chr"
                i += 1
            else:
                out.append(c)
                i += 1
        elif state == "text":
            if code[i:i + 3] == '"""':
                state = "code"
                i += 3
            else:
                i += 1
        elif state == "str":
            if c == "\\":
                i += 2
            elif c == '"':
                state = "code"
                i += 1
            else:
                i += 1
        else:  # chr
            if c == "\\":
                i += 2
            elif c == "'":
                state = "code"
                i += 1
            else:
                i += 1
    return "".join(out)

def is_ref(text, name):
    """Bare same-package identifier (not a field access) or fully-qualified."""
    if re.search(r"(?<![\w.])" + re.escape(name) + r"\b", text):
        return True
    return bool(re.search(r"\bai\.onezion\.phoneclip\." + re.escape(name) + r"\b", text))

def simple(name):
    if name.startswith("."):
        return name[1:]
    prefix = "ai.onezion.phoneclip."
    if name.startswith(prefix):
        return name[len(prefix):]
    return name.rsplit(".", 1)[-1]

# ---- inventory (fails closed on an empty/stale scan) -----------------------
if not pkgdir.is_dir():
    structural(f"missing source package {pkgdir}")

java = sorted(pkgdir.glob("*.java"))
plugin = [p for p in java if p.name.startswith("ScreenTime")]
host = [p for p in java if not p.name.startswith("ScreenTime")]

if not (pkgdir / "ScreenTimePlugin.java").is_file():
    structural("facade ScreenTimePlugin.java is missing")
if len(plugin) < 2:
    structural(f"found only {len(plugin)} ScreenTime*.java source(s); refusing a vacuous pass")
if len(host) < 2:
    structural(f"found only {len(host)} host source(s); refusing a vacuous pass")
if not manifest_path.is_file():
    structural(f"missing {manifest_path}")

stray = [p for p in (root / "src").rglob("ScreenTime*.java") if p.parent != pkgdir]
check("ScreenTime sources stay in one package", not stray,
      "stray: " + ", ".join(str(p.relative_to(root)) for p in stray))

# ---- host -> plugin --------------------------------------------------------
host_refs = {}
for p in host:
    text = strip_strings(strip_comments(p.read_text(encoding="utf-8", errors="replace")))
    refs = set(re.findall(r"(?<![\w.])ScreenTime[A-Za-z0-9_]*\b", text))
    refs |= set(re.findall(r"\bai\.onezion\.phoneclip\.(ScreenTime[A-Za-z0-9_]*)\b", text))
    if refs:
        host_refs[p.name] = refs

unexpected = []
used_debt = set()
for fname in sorted(host_refs):
    for cls in sorted(host_refs[fname]):
        if cls == FACADE:
            continue
        edge = (fname, cls)
        if edge in HOST_DEBT:
            used_debt.add(edge)
            debt(f"host {fname} -> {cls}", HOST_DEBT[edge])
        else:
            unexpected.append(f"{fname} -> {cls}")

check("host->plugin facade only", not unexpected,
      "unexpected: " + ", ".join(unexpected))
check("host actually uses the facade",
      any(FACADE in refs for refs in host_refs.values()),
      "no host file references ScreenTimePlugin")
for edge in sorted(set(HOST_DEBT) - used_debt):
    warn(f"known host debt no longer present: {edge[0]} -> {edge[1]} (update the baseline)")

# ---- plugin -> host (identifiers) -----------------------------------------
host_classes = {p.stem for p in host}
unexpected_plugin = []
used_plugin_edges = set()
for p in plugin:
    text = strip_strings(strip_comments(p.read_text(encoding="utf-8", errors="replace")))
    for name in sorted(host_classes):
        if not is_ref(text, name):
            continue
        edge = (p.name, name)
        if edge in PLUGIN_HOST:
            used_plugin_edges.add(edge)
            debt(f"plugin {p.name} -> {name}", "known plugin->host edge")
        else:
            unexpected_plugin.append(f"{p.name} -> {name}")

check("plugin->host allowlist", not unexpected_plugin,
      "unexpected: " + ", ".join(unexpected_plugin))
for edge in sorted(set(PLUGIN_HOST) - used_plugin_edges):
    warn(f"known plugin->host edge no longer present: {edge[0]} -> {edge[1]} (update the baseline)")

# ---- plugin -> host (literal component names) ------------------------------
host_components = {n for n in host_classes if n.endswith(COMPONENT_SUFFIXES)}
unexpected_literals = []
used_literals = set()
for p in plugin:
    text = strip_comments(p.read_text(encoding="utf-8", errors="replace"))
    for literal in re.findall(r'"((?:\\.|[^"\\\n])*)"', text):
        for name in sorted(host_components):
            if name not in literal:
                continue
            edge = (p.name, name)
            if edge in PLUGIN_HOST_LITERALS:
                used_literals.add(edge)
                debt(f"plugin {p.name} names {name} in a literal", PLUGIN_HOST_LITERALS[edge])
            else:
                unexpected_literals.append(f"{p.name} -> {name}")

check("plugin->host component literals allowlist", not unexpected_literals,
      "unexpected: " + ", ".join(unexpected_literals))
for edge in sorted(set(PLUGIN_HOST_LITERALS) - used_literals):
    warn(f"known literal edge no longer present: {edge[0]} -> {edge[1]} (update the baseline)")

# ---- manifest entry points -------------------------------------------------
try:
    tree = ET.parse(manifest_path)
except ET.ParseError as exc:
    structural(f"cannot parse {manifest_path}: {exc}")

declared = {}
for tag in ("activity", "service", "receiver", "provider"):
    for el in tree.iter(tag):
        raw = el.get(ANDROID + "name")
        if raw:
            declared[simple(raw)] = el

plugin_entries = {n for n in declared if n.startswith("ScreenTime") or n == "CaptureNowActivity"}
unexpected_entries = sorted(plugin_entries - MANIFEST_DEBT)
missing_entries = sorted(MANIFEST_DEBT - plugin_entries)

check("manifest entry points are the known four", not unexpected_entries,
      "unexpected: " + ", ".join(unexpected_entries))
for name in missing_entries:
    warn(f"known manifest entry point absent: {name} (update the baseline)")

access = declared.get("ScreenTimeAccessibilityService")
if access is not None:
    perm_ok = access.get(ANDROID + "permission") == "android.permission.BIND_ACCESSIBILITY_SERVICE"
    check("accessibility service keeps its binder permission", perm_ok,
          f"permission={access.get(ANDROID + 'permission')!r}")
    resource = ""
    for meta in access.findall("meta-data"):
        if meta.get(ANDROID + "name") == "android.accessibilityservice":
            resource = meta.get(ANDROID + "resource", "")
    check("accessibility service keeps @xml/screentime_accessibility",
          resource == "@xml/screentime_accessibility",
          f"resource={resource!r}")
    check("accessibility config resource exists",
          (root / "res" / "xml" / "screentime_accessibility.xml").is_file(),
          "missing res/xml/screentime_accessibility.xml")

tile = declared.get("ScreenTimeCaptureTileService")
if tile is not None:
    check("tile service keeps its binder permission",
          tile.get(ANDROID + "permission") == "android.permission.BIND_QUICK_SETTINGS_TILE",
          f"permission={tile.get(ANDROID + 'permission')!r}")

activity = declared.get("ScreenTimeActivity")
if activity is not None:
    check("ScreenTimeActivity stays unexported",
          activity.get(ANDROID + "exported") == "false",
          f"exported={activity.get(ANDROID + 'exported')!r}")

capture = declared.get("CaptureNowActivity")
if capture is not None:
    check("CaptureNowActivity stays exported for the tile",
          capture.get(ANDROID + "exported") == "true",
          f"exported={capture.get(ANDROID + 'exported')!r}")

print(f"RESULT [{label}]: {passed} passed, {failed} failed")
sys.exit(1 if failed else 0)
PY
}

echo "plugin boundary check -- root: $ROOT"

source_ok=1
if run_check "$ROOT" "source"; then
    echo "PASS  source baseline holds"
else
    rc=$?
    echo "FAIL  source baseline violated (exit $rc)"
    source_ok=0
fi

# ---- synthetic fixtures: prove the guard is not decorative -----------------
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT

write_manifest() {
    local dir="$1"
    cat > "$dir/AndroidManifest.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application>
        <activity android:name=".ScreenTimeActivity" android:exported="false" />
        <activity android:name=".CaptureNowActivity" android:exported="true" />
        <service android:name=".ScreenTimeCaptureTileService" android:exported="true"
            android:permission="android.permission.BIND_QUICK_SETTINGS_TILE" />
        <service android:name=".ScreenTimeAccessibilityService" android:exported="true"
            android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
            <meta-data android:name="android.accessibilityservice"
                android:resource="@xml/screentime_accessibility" />
        </service>
    </application>
</manifest>
XML
    mkdir -p "$dir/res/xml"
    printf '%s\n' '<accessibility-service xmlns:android="http://schemas.android.com/apk/res/android" />' \
        > "$dir/res/xml/screentime_accessibility.xml"
}

write_clean_fixture() {
    local dir="$1"
    mkdir -p "$dir/src/ai/onezion/phoneclip"
    cat > "$dir/src/ai/onezion/phoneclip/ScreenTimePlugin.java" <<'JAVA'
package ai.onezion.phoneclip;
final class ScreenTimePlugin {
    static final boolean CONTENT_SHIPPED = true;
    static void init(Object c) {}
}
JAVA
    cat > "$dir/src/ai/onezion/phoneclip/ScreenTimeStore.java" <<'JAVA'
package ai.onezion.phoneclip;
final class ScreenTimeStore {}
JAVA
    cat > "$dir/src/ai/onezion/phoneclip/ScreenTimeAccessibilityService.java" <<'JAVA'
package ai.onezion.phoneclip;
final class ScreenTimeAccessibilityService {
    boolean on() { return Config.stOn(this); }
    static final String MARK = "SecureProbeActivity";
}
JAVA
    cat > "$dir/src/ai/onezion/phoneclip/Config.java" <<'JAVA'
package ai.onezion.phoneclip;
final class Config {
    static boolean stOn(Object c) { return false; }
}
JAVA
    cat > "$dir/src/ai/onezion/phoneclip/Devices.java" <<'JAVA'
package ai.onezion.phoneclip;
final class Devices {
    boolean shipped() { return ScreenTimePlugin.CONTENT_SHIPPED; }
}
JAVA
    cat > "$dir/src/ai/onezion/phoneclip/ClipService.java" <<'JAVA'
package ai.onezion.phoneclip;
final class ClipService {
    void boot() { ScreenTimePlugin.init(this); }
}
JAVA
    cat > "$dir/src/ai/onezion/phoneclip/SecureProbeActivity.java" <<'JAVA'
package ai.onezion.phoneclip;
final class SecureProbeActivity {}
JAVA
    write_manifest "$dir"
}

selftest_fail=0

CLEAN="$T/clean"
write_clean_fixture "$CLEAN"
if run_check "$CLEAN" "fixture-clean" > "$T/clean.out" 2>&1; then
    echo "PASS  self-test: clean fixture accepted"
else
    echo "FAIL  self-test: clean fixture rejected"
    cat "$T/clean.out"
    selftest_fail=1
fi

DIRTY="$T/dirty"
write_clean_fixture "$DIRTY"
cat > "$DIRTY/src/ai/onezion/phoneclip/Http.java" <<'JAVA'
package ai.onezion.phoneclip;
final class Http { static boolean ok() { return true; } }
JAVA
cat > "$DIRTY/src/ai/onezion/phoneclip/Devices.java" <<'JAVA'
package ai.onezion.phoneclip;
final class Devices {
    boolean shipped() { return ScreenTimePlugin.CONTENT_SHIPPED; }
    ScreenTimeStore leak() { return new ScreenTimeStore(); }
}
JAVA
cat > "$DIRTY/src/ai/onezion/phoneclip/ScreenTimeStore.java" <<'JAVA'
package ai.onezion.phoneclip;
final class ScreenTimeStore {
    boolean leak() { return Http.ok(); }
}
JAVA
if run_check "$DIRTY" "fixture-dirty" > "$T/dirty.out" 2>&1; then
    echo "FAIL  self-test: dirty fixture was accepted"
    cat "$T/dirty.out"
    selftest_fail=1
else
    rc=$?
    if [ "$rc" -ne 1 ]; then
        echo "FAIL  self-test: dirty fixture exited $rc, expected 1"
        cat "$T/dirty.out"
        selftest_fail=1
    elif ! grep -q 'unexpected: Devices.java -> ScreenTimeStore' "$T/dirty.out"; then
        echo "FAIL  self-test: host->plugin violation not reported"
        cat "$T/dirty.out"
        selftest_fail=1
    elif ! grep -q 'unexpected: ScreenTimeStore.java -> Http' "$T/dirty.out"; then
        echo "FAIL  self-test: plugin->host violation not reported"
        cat "$T/dirty.out"
        selftest_fail=1
    else
        echo "PASS  self-test: dirty fixture rejected with both violations"
    fi
fi

EMPTY="$T/empty"
mkdir -p "$EMPTY/src"
if run_check "$EMPTY" "fixture-empty" > "$T/empty.out" 2>&1; then
    echo "FAIL  self-test: empty tree passed (vacuous scan)"
    selftest_fail=1
else
    rc=$?
    if [ "$rc" -ne 2 ]; then
        echo "FAIL  self-test: empty tree exited $rc, expected structural 2"
        cat "$T/empty.out"
        selftest_fail=1
    else
        echo "PASS  self-test: empty tree refused (structural, exit 2)"
    fi
fi

if [ "$source_ok" -ne 1 ] || [ "$selftest_fail" -ne 0 ]; then
    echo "RESULT: FAIL"
    exit 1
fi
echo "RESULT: PASS (source baseline + 3 self-tests)"
