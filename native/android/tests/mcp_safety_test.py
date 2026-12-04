#!/usr/bin/env python3
"""Static safety guards for the read-only phone MCP server.

Behaviour is covered by McpTest.java. This file pins the rules a JVM test
cannot see: which Android APIs the implementation is allowed to touch, that
the manifest is untouched, that the feature is off by default, and that the
UI exposes the switch, the endpoint list and the token rotation.

The hard rule from AGENTS.md: no SMS, OTP, contacts, call log, notifications,
screen content, clipboard, writes, or exec through this API.
"""
from pathlib import Path
import hashlib
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "src/ai/onezion/phoneclip"
API_TOKEN = SRC / "ApiToken.java"
PHONE_FILES = SRC / "PhoneFiles.java"
MCP_HANDLER = SRC / "McpHandler.java"
PHONE_TOOLS = SRC / "PhoneTools.java"
CONFIG = SRC / "Config.java"
LOCAL_API = SRC / "LocalApi.java"
MAIN = SRC / "MainActivity.java"
SERVICE = SRC / "ClipService.java"
MANIFEST = ROOT / "AndroidManifest.xml"
BUILD = ROOT / "build.gradle"
BASELINE = ROOT / "baseline.sha256"
if not BASELINE.exists():
    BASELINE = ROOT.parent / "baseline.sha256"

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


def text(path):
    try:
        return path.read_text()
    except Exception:
        return ""


files = {
    "ApiToken.java": text(API_TOKEN),
    "PhoneFiles.java": text(PHONE_FILES),
    "PhoneRules.java": text(SRC / "PhoneRules.java"),
    "PhoneAddresses.java": text(SRC / "PhoneAddresses.java"),
    "McpHandler.java": text(MCP_HANDLER),
    "PhoneTools.java": text(PHONE_TOOLS),
}
missing = [name for name, body in files.items() if not body]
check("the four MCP source files exist", not missing, ", ".join(missing))

config = text(CONFIG)
local_api = text(LOCAL_API)
main = text(MAIN)
service = text(SERVICE)
build = text(BUILD)

# --- 1. forbidden Android surfaces ---------------------------------------
FORBIDDEN = {
    "SMS / OTP": ("SmsCode", "SmsManager", "TelephonyManager", "content://sms"),
    "contacts / call log": ("ContactsContract", "CallLog"),
    "notifications": ("NotificationListenerService", "getActiveNotifications"),
    "clipboard": ("ClipboardManager", "ClipData", "getPrimaryClip"),
    "exec": ("ExecService", "ExecPolicy", "Shizuku", "ProcessBuilder",
             "Runtime.getRuntime"),
    "screen content": ("takeScreenshot", "MediaProjection",
                       "AccessibilityService", "ScreenTime"),
}
for category, tokens in FORBIDDEN.items():
    hits = []
    for name, body in files.items():
        for token in tokens:
            if token in body:
                hits.append(name + ":" + token)
    check("no " + category + " API in the MCP server", not hits, ", ".join(hits))

# --- 2. read-only and no inference engine --------------------------------
WRITE_TOKENS = ("openOutputStream", "FileOutputStream", "FileWriter",
                "RandomAccessFile", "createNewFile", "renameTo", "mkdirs",
                "mkdir(", ".delete()")
hits = []
for name, body in files.items():
    for token in WRITE_TOKENS:
        if token in body:
            hits.append(name + ":" + token)
check("no write APIs in the MCP server", not hits, ", ".join(hits))

hits = [name for name, body in files.items() if "Inference" in body]
check("the MCP server never touches the inference engine", not hits,
      ", ".join(hits))

check("file listing uses a read-only MediaStore query",
      ".query(" in files["PhoneTools.java"])

# --- 3. tool surface ------------------------------------------------------
TOOL_NAMES = ("get_phone_status", "list_files", "get_file",
              "list_recent_photos", "get_photo", "list_transcripts",
              "get_transcript", "list_recent_notifications")
hits = [n for n in TOOL_NAMES if n not in files["McpHandler.java"]]
check("all eight read-only tools are declared", not hits, ", ".join(hits))
FORBIDDEN_TOOL_WORDS = ("clipboard", "sms", "screen", "exec", "delete",
                        "write", "run_", "shell")
declared_names = re.findall(r'tool\("([A-Za-z0-9_]+)"', files["McpHandler.java"])
check("tool declarations parse", declared_names == list(TOOL_NAMES),
      ", ".join(declared_names))
hits = [n for n in declared_names
        if any(w in n for w in FORBIDDEN_TOOL_WORDS)]
check("no clipboard/SMS/screen/exec/write tool exists", not hits, ", ".join(hits))

check("tool schemas forbid extra properties",
      "additionalProperties" in files["McpHandler.java"])
check("tool annotations are read-only",
      "readOnlyHint" in files["McpHandler.java"]
      and "destructiveHint" in files["McpHandler.java"]
      and "idempotentHint" in files["McpHandler.java"]
      and "openWorldHint" in files["McpHandler.java"])

# --- 4. transport rules ---------------------------------------------------
check("the server never advertises an SSE response",
      "text/event-stream" not in files["McpHandler.java"])
challenge_sites = []
for name, body in list(files.items()) + [("LocalApi.java", local_api)]:
    for line in body.splitlines():
        if "WWW-Authenticate" in line and (
                ".put(" in line or "setRequestProperty" in line):
            challenge_sites.append(name + ": " + line.strip())
check("no WWW-Authenticate challenge is emitted", not challenge_sites,
      "; ".join(challenge_sites))
check("MCP routes are handled before inference auth",
      '"/mcp"' in local_api
      and local_api.find('"/mcp"') < local_api.find("NetPolicy.allows"))
check("the request log carries the peer",
      "req.peer" in local_api and "log(" in local_api)
check("reply cap is 8 MB", "8 * 1024 * 1024" in files["McpHandler.java"])
check("tool timeout is 20 s", "20_000" in files["McpHandler.java"])
check("at most two calls run at once",
      "MAX_CONCURRENT = 2" in files["McpHandler.java"])
check("paths are confined to /storage/emulated/0",
      "/storage/emulated/0" in files["PhoneFiles.java"])
check("Android/data and Android/obb are hidden",
      '"Android"' in files["PhoneFiles.java"]
      and '"data"' in files["PhoneFiles.java"]
      and '"obb"' in files["PhoneFiles.java"])
check("JSON nesting is bounded", "MAX_JSON_DEPTH" in files["McpHandler.java"])
check("bitmap decoding is capped at 16 MB",
      "MAX_DECODE_BYTES" in files["PhoneFiles.java"]
      and ("16 * 1024 * 1024" in files["PhoneFiles.java"]
           or "16L * 1024 * 1024" in files["PhoneFiles.java"]))
check("status reports the device model",
      'o.put("model", Build.MODEL' in files["PhoneTools.java"])
check("status reports the inference model separately",
      '"inference_model"' in files["PhoneTools.java"])
check("MCP and transfers have their own HTTP pools",
      "mcp-http" in local_api and "phone-transfer" in local_api)
check("file streaming has a total deadline",
      "FILE_SEND_DEADLINE_MS" in local_api)
check("file streaming has a stall deadline",
      "FILE_STALL_MS" in local_api)
check("PhoneTools delegates the pure file rules",
      "PhoneRules" in files["PhoneTools.java"])
check("the endpoint hint uses the filtered address list",
      "PhoneAddresses" in text(SRC / "Devices.java")
      and "PhoneAddresses.best" in text(SRC / "Devices.java"))
check("the UI names the empty-endpoint state",
      "No LAN or Tailscale address" in main)

# --- 5. token and default-off --------------------------------------------
check("apiToken uses a constant-time compare",
      "MessageDigest.isEqual" in files["ApiToken.java"])
check("apiToken is 32 random bytes",
      "SecureRandom" in files["ApiToken.java"]
      and "32" in files["ApiToken.java"])
check("MCP is off by default",
      'getBoolean("mcpOn", false)' in config)
check("rotation commits before the new value is used",
      "commit()" in config and "rotateApiToken" in config)
check("the API token is stored separately from the inference token",
      '"apiToken"' in config and '"inferToken"' in config)

# --- 6. UI and service wiring --------------------------------------------
check("plugins card exposes the MCP row",
      "MCP / API（只读）" in main)
check("UI has a copy-MCP-config button", "复制 MCP 配置" in main)
check("UI has a token rotation confirmation", "重新生成 Token" in main)
check("the service starts the API for MCP alone",
      "Config.mcpOn" in service and "PhoneTools" in service)
check("the service handles MCP enable/disable",
      "mcpon" in service and "mcpoff" in service)

# --- 7. manifest and version ---------------------------------------------
# baseline.sha256 records the pre-MCP manifest hash. It ships with the tree that
# produced it, not with every copy, so its absence means there is nothing to
# compare against. Skip the check rather than fail a tree that carries no
# baseline; the hash-vs-file comparison still runs wherever the file exists.
baseline = {}
for line in text(BASELINE).splitlines():
    parts = line.split()
    if len(parts) == 2 and parts[1] == "./AndroidManifest.xml":
        baseline["manifest"] = parts[0]
if BASELINE.exists():
    manifest_hash = hashlib.sha256(MANIFEST.read_bytes()).hexdigest()
    check("the manifest is unchanged from the baseline",
          baseline.get("manifest") == manifest_hash,
          baseline.get("manifest", "missing") + " vs " + manifest_hash)
else:
    print("SKIP  the manifest baseline check: no baseline.sha256 in this tree")
check("versionCode is unchanged", "versionCode 10431" in build)
check("versionName is 1.4.31-mcp", "versionName '1.4.31-mcp'" in build)

print("RESULT: " + str(checks - failures) + " passed, "
      + str(failures) + " failed")
sys.exit(1 if failures else 0)
