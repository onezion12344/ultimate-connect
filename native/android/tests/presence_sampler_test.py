#!/usr/bin/env python3
"""Presence after the screen-broadcast ANR hotfix.

Evidence (Ace 3 Pro PJX110, 29 ANRs 2026-12-03..04): every SCREEN_ON /
SCREEN_OFF broadcast produced an ANR because the process was frozen by the
ColorOS Hans freezer — the main thread never ran, so moving work to a
background handler could not help. The fix is to stop holding a runtime
receiver for those actions entirely.

Contract enforced here:
  * no SCREEN_ON / SCREEN_OFF / USER_PRESENT action in the manifest or in any
    Java source, and no runtime registerReceiver call anywhere;
  * the presence wire pair is unchanged: presence=busy|idle&presence_since=;
  * the 60 s in-service watchdog tick samples presence and fires one immediate
    heartbeat only when the sampled state has not already been sent;
  * the state/since rule lives in the pure Presence class, compiled and run
    here (no device, Gradle, network or android.jar).
"""
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "src/ai/onezion/phoneclip"
MANIFEST = ROOT / "AndroidManifest.xml"
BUILD = ROOT / "build.gradle"
SERVICE = SRC / "ClipService.java"
DEVICES = SRC / "Devices.java"
PRESENCE = SRC / "Presence.java"
JAVA_TEST = ROOT / "tests/PresenceSamplerTest.java"

checks = 0
failures = 0


def check(name, ok, detail=""):
    global checks, failures
    checks += 1
    if ok:
        print("PASS  " + name)
    else:
        failures += 1
        print("FAIL  " + name + (("  (" + detail + ")") if detail else ""))


def body_of(src, needle):
    """Text between the first '{' after needle and its matching '}'."""
    if needle not in src:
        return ""
    start = src.index(needle)
    open_at = src.index("{", start)
    depth = 0
    for i in range(open_at, len(src)):
        c = src[i]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return src[open_at + 1:i]
    raise ValueError("unbalanced braces after: " + needle)


service = SERVICE.read_text()
devices = DEVICES.read_text()
manifest = MANIFEST.read_text()
build = BUILD.read_text()
java_files = sorted(SRC.rglob("*.java"))

# --- 1. no forbidden broadcast actions anywhere ---------------------------
FORBIDDEN_SOURCE = (
    "ACTION_SCREEN_ON", "ACTION_SCREEN_OFF", "ACTION_USER_PRESENT",
    "android.intent.action.SCREEN_ON", "android.intent.action.SCREEN_OFF",
    "android.intent.action.USER_PRESENT",
)
offenders = []
for f in java_files:
    text = f.read_text()
    for token in FORBIDDEN_SOURCE:
        if token in text:
            offenders.append(f.name + ": " + token)
check("no SCREEN_ON/OFF/USER_PRESENT action in any Java source",
      not offenders, ", ".join(offenders))

manifest_offenders = [t for t in
                      ("android.intent.action.SCREEN_ON",
                       "android.intent.action.SCREEN_OFF",
                       "android.intent.action.USER_PRESENT")
                      if t in manifest]
check("manifest registers no SCREEN_ON/OFF/USER_PRESENT receiver",
      not manifest_offenders, ", ".join(manifest_offenders))

# --- 2. no runtime receiver registration at all ---------------------------
runtime_offenders = [f.name for f in java_files if "registerReceiver(" in f.read_text()]
check("no source file calls registerReceiver()",
      not runtime_offenders, ", ".join(runtime_offenders))
check("ClipService declares no BroadcastReceiver",
      "BroadcastReceiver" not in service and "presenceReceiver" not in service)
check("ClipService keeps no IntentFilter", "IntentFilter" not in service)

# --- 3. presence sampled on the existing background ticks -----------------
watchdog = body_of(service, "private final Runnable pollWatchdog")
check("60 s watchdog tick samples presence",
      "samplePresence()" in watchdog)
sampler = body_of(service, "private void samplePresence()")
check("presence sampler runs on the service handler (Devices.presenceNow)",
      "Devices.presenceNow(this)" in sampler)
check("presence sampler gates on an unsent state",
      "Devices.presenceUnsent(" in sampler)
check("presence sampler fires the immediate heartbeat",
      "presenceHeartbeat.run()" in sampler)
heartbeat = body_of(service, "Runnable presenceHeartbeat")
check("immediate heartbeat still targets /v1/devices",
      '"/v1/devices?"' in heartbeat)
check("immediate heartbeat still carries the heartbeat params",
      "Devices.heartbeatParams(this)" in heartbeat)
check("immediate heartbeat still authenticates with Config.token(this)",
      "Config.token(this)" in heartbeat)

# --- 4. wire format unchanged ---------------------------------------------
check("Devices keeps the host-tested presenceState delegator",
      "static String presenceState(boolean interactive, boolean keyguardLocked)" in devices
      and "return Presence.stateOf(interactive, keyguardLocked);" in devices)
heartbeat_params = body_of(devices, "static String heartbeatParams(Context c)")
check("heartbeat payload still samples presence",
      "presenceNow(c)" in heartbeat_params)
check("heartbeat payload still appends the presence pair",
      "presenceParams(" in heartbeat_params)
check("presence wire pair is unchanged",
      '"presence=" + ps[0] + "&presence_since=" + ps[1]' in devices)
check("presence sampling marks the pair it puts on the wire",
      "markPresenceSent(" in heartbeat_params)

# --- 5. version pin for the same-version rollback -------------------------
check("versionCode stays 10431", "versionCode 10431" in build)
# This overlay keeps its own reviewed versionName (the hotfix used 1.4.31-anrfix,
# the UI pass used 1.4.31-ui, this MCP pass uses 1.4.31-mcp); the versionCode pin
# is what makes a same-version rollback installable.
check("versionName is 1.4.31-mcp", "versionName '1.4.31-mcp'" in build)

# --- 6. pure presence class, compiled and executed ------------------------
check("pure Presence class exists", PRESENCE.is_file())
if PRESENCE.is_file():
    with tempfile.TemporaryDirectory() as tmp:
        compiled = subprocess.run(
            ["javac", "--release", "17", "-d", tmp, str(PRESENCE), str(JAVA_TEST)],
            capture_output=True, text=True)
        check("presence host test compiles", compiled.returncode == 0,
              compiled.stderr.strip())
        if compiled.returncode == 0:
            run = subprocess.run(
                ["java", "-cp", tmp, "ai.onezion.phoneclip.PresenceSamplerTest"],
                capture_output=True, text=True)
            print(run.stdout, end="")
            if run.stderr:
                print(run.stderr, end="")
            check("presence host test passes", run.returncode == 0)

print()
print("RESULT: %d checks, %d passed, %d failed" %
      (checks, checks - failures, failures))
sys.exit(0 if failures == 0 else 1)
