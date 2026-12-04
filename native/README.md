# native/ — the native body of OneZion Connect

`native/` is the **native body** of OneZion Connect: an Android app plus a
native macOS menu-bar app that join one phone and one Mac without a server in
between. A photo taken on the phone lands on the Mac clipboard in a second or
two; a file shared to the app arrives on both clipboards as an actual file, not a
compressed thumbnail; and files travel the other way too. Everything rides a
plain HTTP channel between the two devices over the same LAN or a Tailscale
tailnet. There is no cloud service, no account, no relay and no Electron — the
Mac side is a ~2 MB Swift/AppKit bundle with its own HTTP server, and the phone
side is a Java foreground service with a share target, a Quick Settings tile and
a bottom-tab UI.

## Capabilities

| Capability | How it is used | Notes |
|---|---|---|
| Photo → Mac clipboard | Take a photo, nothing else | Watches the whole gallery (screenshots and saved images included), 1–3 s; can be narrowed to `DCIM/Camera` |
| File clipboard, both ways | System share sheet, or "choose file / choose photo" in the app | The clipboard holds the file itself on both ends; multi-select is supported |
| Send the current clipboard | Quick Settings tile "send clipboard" | Android 13+ forbids background clipboard reads, so it is one deliberate tap |
| File push, Mac → phone | Menu bar → "share file to phone…" | Separate from the clipboard: a drag-and-drop window, streamed in 512 KB chunks, destination is a setting |
| Sidecar file browser | Menu bar → "phone files…" | Reuses the same connection, no ADB; browse, pick, download to `~/Downloads/PhoneClip` |
| Voice transcription relay | Share or pick audio/video → "transcribe" | Chunked upload; the Mac relays to the owner's loopback OpenAI-compatible ASR gateway, so the phone holds no provider key |
| Video / audio compression | Share a video → 720p; share audio → AAC 96 kbps | MediaCodec only, no bundled ffmpeg; the audio track is copied as-is when it is already AAC |
| On-device model | "Devices" tab → inference service | Gemma 4 E2B via LiteRT-LM, OpenAI-compatible listener on port 8765 |
| Read-only MCP server | Plugins tab → "MCP / API (read-only)"; `POST /mcp` on the phone | Runs on the phone inside its own HTTP server on `:8765`, off by default. Seven read-only tools (status, files, photos, transcripts) plus a GET mirror under `/v1/phone/*`; every peer needs the API token, loopback included |
| Device registry and owner presence | "Devices" tab, menu bar, `/v1/devices`, `/v1/presence` | Every request carries identity and a `busy`/`idle` presence sample; online means a heartbeat within 8 minutes |
| Controlled shell exec | `POST /v1/sidecar/exec`, or `tools/phone.sh exec` | argv only — never a shell string — run as the shell user through Shizuku, checked against an allowlist on the phone, 30/min. **Off by default** |

## Build and install

Both halves build with the platform toolchains already on the machine; no Node,
no Electron, no packaging step.

```bash
# Android APK — gradle wrapper, output at native/android/build/PhoneClip.apk
cd native/android
./build.sh

# macOS menu-bar app — output at native/mac/build/OneZion Connect.app
native/mac/build-app.sh

# Install the Mac app and its login agent, then print the LAN/Tailscale address
# and token to type into the phone
cd native/android && ./install-mac.sh
```

Phone side: open the app, paste the address and token, press **start bridge**,
grant photo access, then allow autostart and background activity in the system
settings. Deployment and device acceptance live in `native/android/`:

```bash
./deploy-phone.sh <adb-serial>      # install, grant, configure, send a test image
./selftest.sh <adb-serial>          # sidecar, transcription, 720p, AAC, inference
./ci-pull.sh                        # fetch the newest CI APK and hand the phone a link
```

Host tests need no device. They live under `native/android/tests/`:

```bash
tests/logic_test.sh                 # OTA version compare, hashing, SMS code predicate
tests/exec_policy_test.sh           # every allow and refuse branch of ExecPolicy
tests/screentime_test.sh            # timeline stitching, categories, capture guard
tests/inference_test.sh             # catalog, URLs, policy, OpenAI protocol, queue
tests/wiki_feed_test.sh             # feed records and the privacy redactions
python3 tests/server_test.py         # full Mac HTTP protocol suite, two simulated phones
```

The Mac protocol suite needs a built `native/mac/build/OneZion Connect.app` —
`build-app.sh` and `install-mac.sh` build it first, and `server_test.py` expects
to find it there.

## Notification feed (off by default)

The feed keeps the app name, title, text and time of recent notifications, shortened
(title 80 characters, text 200) with every run of four or more digits masked as `####`.
Any message that carries a verification code is dropped whole, and messaging and social
apps keep only the app name and time, with no title or text. At most the last 50 entries
are held, in memory only: nothing is written to disk, and nothing leaves the phone unless
an authorised MCP client calls `list_recent_notifications`. To enable it, grant
OneZion Connect in the system Notification access setting and turn on the in-app
`notifFeedOn` switch (`Config.setNotifFeedOn`); until both are on, the tool returns an
error. The listener is read-only and adapted from Phone-MCP (MIT), see
`android/THIRD_PARTY_NOTICES.md`.

## Privacy and safety rules

- **No cloud relay.** Bytes move directly between the owner's devices, over the
  LAN or a Tailscale tailnet. Nothing is uploaded to a third-party service at
  runtime; the only optional outbound call is the transcription endpoint the
  owner configures themselves.
- **SMS verification codes never leave the phone.** `SmsCode.isVerification` is
  the exclusion predicate. No feed, export, clipboard or API may carry OTP text,
  codes, phone numbers or contact names.
- **Screen content capture is not shipped.** The screen-time plugin publishes
  metadata only (per-app usage time, unlocks, screen-on). Whole-display
  screenshots cannot prove window ownership and may include notifications,
  overlays, passwords and OTPs, so automatic capture is disabled, the
  accessibility service is not registered and no frames or OCR are produced.
- **Exec is allowlisted and off by default.** `Config.remoteExec` starts false.
  The phone re-checks every argv against `ExecPolicy`; nothing the Mac sends can
  widen it. `exec` commands are queued with zero retries so a key press cannot
  run twice.
- Sources are allowlisted: loopback, Tailscale (`100.64/10`) and RFC1918 only;
  anything else gets 403. Every route needs a token — the phone token for phone
  routes, a separate read-only API token for `/mcp` and the read-only GETs.

## Internal identifiers

The project was called PhoneClip before it became the native body of OneZion Connect,
and the internal names deliberately keep the old spelling so where an installed phone
looks for its own state does not change:

- Android package `ai.onezion.phoneclip`
- LaunchAgent `ai.onezion.phoneclip.mac`
- Config dir `~/Library/Application Support/PhoneClip`
- APK asset `PhoneClip.apk`, daemon header `X-PhoneClip-Token`

Renaming any of them breaks OTA updates on phones already in the field and
requires a migration. Do not rename them casually.

See `ARCHITECTURE.md` for how the two halves talk to each other.
