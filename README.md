# OneZion Connect

**Your phone becomes part of your Mac.** OneZion Connect is a native Android app and a
native macOS menu-bar app that move the clipboard, photos, files and transcripts between
the two — plus a short list of controlled actions — over your own Wi-Fi or a Tailscale
tailnet. No cloud service, no account.

- **Download for Android (APK)** —
  <https://github.com/onezion12344/ultimate-connect/releases/latest/download/OneZion-Connect.apk>
- **Download for macOS (DMG)** —
  <https://github.com/onezion12344/ultimate-connect/releases/latest/download/OneZion-Connect-mac.dmg>

Version 1.5.0 · MIT · [all releases](https://github.com/onezion12344/ultimate-connect/releases).
The Mac app is not notarised, so the first launch needs right-click → Open. Setup —
install the Mac app, install the APK on the phone and grant its permissions, then connect
the phone with the Mac's address and token — is in [`native/README.md`](native/README.md),
together with the full capability list and the privacy rules.

## Browser demo

The browser version is a demo. It speaks the same protocol and shows every organ, but it
needs both devices on the same Wi-Fi with both pages open, and browsers do not allow
background clipboard reads, the photo library or file access. That is why the real thing
is the native app.

Browser demo — <https://onezion12344.github.io/ultimate-connect/> ·
Source — <https://github.com/onezion12344/ultimate-connect> · Video — <https://youtu.be/4WtjAogANps> · MIT licensed.

![The lab: the creature in its pool of light, control panels beside it](docs/img/lab-desktop.png)

### Judges, three lines

1. Open the demo. You are the **Brain**; a four-letter room code appears top right.
2. Press **DEMO LIMB**, then **IT'S ALIVE**.
3. Try each organ plate in the limb — HAND, EYE, VOICE, NERVE, PING — and watch the lab log.

### Pair a real phone

On the computer: **LINK → PAIR A PHONE OR TABLET → CREATE OFFER CODE**. A QR code appears
beside the code text. On the phone: **PAIR WITH THE COMPUTER → scan the QR**, or paste the
offer code by hand. Carry the answer back with **COPY ANSWER** and paste it into the
computer, or let the computer's camera read the answer QR. Both devices on the same LAN:
no STUN, no TURN, no signalling service.

![The phone limb: organ plates above the pairing panel](docs/img/lab-phone.png)

### The two bodies

OneZion Connect is one creature with two bodies, and this repository holds both.

- **Web body** — this repository's static page: Brain and Limb, WebRTC or
  BroadcastChannel, every organ, nothing to install.
- **Native body** — `native/`: an Android app and a macOS menu-bar app
  that put a phone photo on the Mac clipboard and move files both ways. The phone also
  runs a read-only MCP server (`POST /mcp` on `:8765`, off by default) that lets an agent
  read phone status, files, photos and transcripts — never the clipboard. Build and
  capabilities in [`native/README.md`](native/README.md).

## Built with Kiro

The web body was built in Kiro: two specs, five steering documents, three hooks, a
read-only reviewer agent, and this final round run as headless Kiro CLI sessions. The
record is in [How this was built](#how-this-was-built-with-kiro).

Licence: MIT, see [`LICENSE`](LICENSE).

---

## Why this exists

The useful part is **PhoneClip**: getting a link you copied on your phone onto your
desktop, or getting a photo from your phone onto your desktop, without emailing it to
yourself. That is the actual job. The creature is the interface that makes the link
legible — you can see what is attached, what is listening, and what just happened.

The creature is the interface, not the product. When the two conflict, the bridge wins.

---

## Run it

No install step and no build step. Serve the folder over HTTP — `file://` works for most
of the app, but browsers block camera, microphone and clipboard there, so a local server
is the honest path.

```bash
cd ultimate-connect
python3 tools/serve.py 8811     # or: npm run serve
```

`tools/serve.py` is a threaded static server. `python3 -m http.server` works for a single
tab but is single-threaded with a listen backlog of 5, so a phone and a computer loading
fourteen scripts at once get connection resets. The bundled server raises the backlog and
threads the requests, which is what the pairing test needs.

Then open **http://127.0.0.1:8811/index.html**.

### Same browser, fastest demo

1. Open the page. You are the **Brain**; a four-letter room code appears top right.
2. Click **DEMO LIMB**. A modal opens running a real limb over the real protocol.
3. Click **IT'S ALIVE**.

The demo limb is not a mock. It speaks the same message bus over a loopback transport, so
it exercises `hello` → `welcome` → telemetry → commands → receipts.

### Two tabs in one browser

Click **OPEN A LIMB**. The new tab joins the same room over `BroadcastChannel`. Nothing to
configure.

### Phone and computer, same network

There is no signalling server, so the two sides carry the connection by hand:

1. On the computer: **LINK → PAIR A PHONE OR TABLET → CREATE OFFER CODE**.
2. Get that code to the phone — scan the QR with the phone's camera, or paste the text that
   sits under it.
3. The phone produces an answer code. **COPY ANSWER** and paste it into the computer's
   **ACCEPT ANSWER**, or hold the phone's answer QR up to the computer's camera.
4. The phone appears in the limb list and its organ is grafted.

Both devices must be on the same LAN. There is no STUN and no TURN, so a link that would
need a relay will not form — that is the stated envelope, not a bug.

---

## Test it

The pure modules are tested with Node's built-in runner. No dependencies.

```bash
npm test            # unit suites: protocol, reflexes, hand, plus protocol properties
npm run check       # syntax-check every file, then run the unit tests
```

Two browser suites drive real headless Chrome over the DevTools Protocol:

```bash
python3 tools/serve.py 8811 &     # they need the app served
npm run test:smoke                # boot, pair tabs, clipboard receipt, IT'S ALIVE
npm run test:pairing              # two isolated profiles: WebRTC only
```

`test:pairing` is the important one. It launches **two separate Chrome profiles**, which
have separate `BroadcastChannel` scopes, so the only way a message can cross is the WebRTC
data channel built from two hand-carried codes. It asserts that isolation first, so the
test cannot pass for the wrong reason.

Both suites exit non-zero on failure and are usable as a gate.

---

## What it does

| Organ | Real capability |
|---|---|
| **Hand** | Clipboard text and files both ways, with receipts and progress |
| **Eye** | The phone's camera becomes the computer's eye, with a snapshot |
| **Voice** | The phone speaks |
| **Nerve** | Send a URL to the other body and open it there |
| **Ping** | Buzz and flash the phone, to find it |
| **Reflexes** | Sensor triggers — sound, tilt, dark, shake, a timer — fire actions |
| **Demo Limb** | A real limb over a loopback bus, so one tab can show every organ |

Every capability has a fallback, and a denied permission is written to the lab log. A
control that silently does nothing is a bug, so there is no such control.

### Hand (PhoneClip)

- **Text, both directions.** The receiving side copies to its clipboard automatically and
  confirms with a receipt. If the clipboard is blocked — permission, no gesture, insecure
  context — the text stays on screen with a **COPY** button and the sender is told it was
  `blocked`, not that it succeeded.
- **Files, both directions.** Up to 50 MiB, chunked at 16 KiB with backpressure, so a
  large file does not stall the channel and the progress bar actually moves. The receiver
  verifies the byte count against the offer and reports a size **mismatch** as a failure. A
  partial transfer is never shown as complete.

### Reflexes

Built-in rules, all toggleable and remembered, plus a rule builder: pick a trigger, an
action, and a threshold.

| Rule | Fires when | Does |
|---|---|---|
| Startle | mic peak > 0.35 | roar: growl, pulse, eye flash (4 s cooldown) |
| Reach | \|tilt\| > 18° | the creature's arm moves to that side |
| Glow | brightness < 0.22 | the eyes glow |
| Laugh | shake > 14 | speaks "It's alive!" |
| Heartbeat | every 6 s with an organ attached | the creature pulses |

### IT'S ALIVE

One button, six seconds: thunder, eyes flash, arms rise, every attached voice speaks,
every limb pulses, then the body settles. Works with no limb attached, using local
fallbacks, and reaches every limb that is.

---

## Design decisions worth knowing

**No server, ever.** Static files only, no third-party request at runtime. Pairing is two
codes carried by hand rather than a signalling service.

**The QR never replaces the code.** A camera can fail on a dim screen or a cracked lens; a
paste cannot. The QR is a convenience drawn over the same text, and the text field beside
it is always the authority — which is also why a denied camera permission degrades to a
paste box instead of an error.

**The receiver auto-accepts files.** A phone-to-computer bridge whose receiving side must
be supervised is not the product. The safety net is the size check and the receipt.

**Degrade visibly.** Every capability has a working fallback, and a denied permission is
logged. A control that silently does nothing is a bug.

**The demo speaks the real protocol.** A demo that bypassed the transport would prove
nothing about the transport.

**Classic scripts, no bundler.** ES modules are blocked by CORS on `file://`, so the app
uses plain `<script>` tags in a fixed order. The tests load those exact files into a `vm`
sandbox, so the code under test is byte-identical to the code the browser runs.

---

## Layout

```
index.html            brain shell, creature SVG, control panels
styles.css            palette, layout, limb page, reduced motion
app.js                picks the role from the URL and mounts one app
js/
  protocol.js         envelope, type registry, validate() — pure
  transport.js        Bus, BroadcastChannel, Loopback, WebRTC — pure
  reflexes.js         evaluate(rules, event, state) — pure
  hand.js             transfer ledger and its panel
  rtc.js              pairing codec, offer/answer, ICE gathering
  organs.js           eye, ear, arm, voice, pulse, and their fallbacks
  creature.js         SVG state machine
  audio.js            synthesised sound
  storage.js          namespaced, failure-tolerant persistence
  limb.js             LimbApp — mounts into a page or the demo modal
  brain.js            BrainApp — limbs, telemetry, reflexes, pairing, log
  util.js             DOM and formatting helpers
tools/dev-check.mjs   syntax + tests, used by the Kiro hooks
tests/                unit suites, loader, and two browser suites
native/               the native body — Android app, macOS menu-bar app
docs/                 brief, submission copy, video script, screenshots
.kiro/                specs, steering, hooks, reviewer agent
```

`.kiro/steering/{product,design,protocol,tech,structure}.md` states what each of these
files owns and where a new organ goes.

---

## How this was built with Kiro

The work was done in slices, each ending with a syntax check and, where it produced
behaviour, a browser assertion. Everything below is in the repository.

- **`.kiro/specs/ultimate-connect/`** — the first build, 2026-12-02:
  `requirements.md`, `design.md` (architecture, protocol, failure modes, rejected
  alternatives), `tasks.md` (the slice plan and its outcome).
- **`.kiro/specs/frankenstein-polish/`** — this round: requirements written in EARS form,
  a design, and tasks ticked as they landed.
- **`.kiro/steering/`** — five documents a future change should read first: `product.md`
  (what the product is and is not), `design.md` (the visual system and why each rule
  exists), `protocol.md` (envelope, limits, message table), `tech.md` (the stack and the
  rules that keep it that stack), `structure.md` (the file map and where a new organ goes).
- **`.kiro/hooks/dev-checks.json`** — `node --check` on a JavaScript file the moment it is
  saved, so a syntax error is caught where it was introduced.
- **`.kiro/hooks/devlog-on-stop.json`** — appends a dated line to `DEVLOG.md` when a
  session ends.
- **`.kiro/hooks/test-on-save.json`** — runs the unit suite when a file under `js/` or
  `tests/` is saved.
- **`.kiro/agents/lab-reviewer.json`** — a read-only reviewer that checks a diff for
  accessibility, protocol safety and test coverage, and writes nothing.
- **`tests/protocol.pbt.test.mjs`** — property-based tests over the protocol and the
  pairing codec.

This final round ran as Kiro CLI sessions, headless with `--no-interactive`, on DeepSeek V4.1 Flash and, for the Patchwork redesign and the notification feed, Claude Sonnet 5.5, both through a local model gateway, one task brief per session. An orchestrating agent outside Kiro prepared the briefs, ran the two headless-Chrome suites outside Kiro's shell
sandbox (which blocks network, even localhost) and reviewed the screenshots. Kiro wrote the specs and almost all of the code, tests and docs.
A handful of commits came from the orchestrator instead (merges, the pairing harness's
permission fix, the README screenshots, and committing one Kiro diff whose session hit its
time budget), and `DEVLOG.md` labels each one.

`DEVLOG.md` records what each slice changed and what broke, including the bugs the browser
tests found that reading the code would not have.

---

## About the name

"PhoneClip" is used here only as a plain description of what this does — clipboard between
phone and computer. There is no affiliation with, or derivation from, any product of that
name. The code, the creature, the protocol and the copy in this repository were written for
this project.

---

## Limits

- **Same LAN only** for cross-device pairing: no STUN, no TURN, by design.
- **A VPN can block pairing.** Chrome gathers connection candidates only on the default
  route unless the page has camera or microphone permission, and with a VPN on that route
  is the tunnel. Pause the VPN, or allow the camera once with EYE. The link error says so.
- **Files are not persisted.** Receipts last for the session; bytes do not survive a
  reload.
- **Speech depends on the OS voices.** Where none exist, the growl stands in and the log
  says so.
- **iOS requires a tap** before audio or vibration will fire. The UI reports it rather than
  failing quietly.
- **The native body is Android and macOS only.** There is no iOS or Windows half.

---

MIT licensed. See `LICENSE`.
