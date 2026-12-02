# ULTIMATE CONNECT

A serverless web page that grafts a phone to a computer as one body.

The computer tab is the **Brain**. The phone or tablet tab is a **Limb**. Once they
are joined, clipboard text and files cross between them in both directions with
receipts, the phone's camera becomes the computer's eye, and a small reflex engine
makes the two react as a single organism.

There is no server, no account, and no build step. Two static files and a folder of
scripts.

**Live:** <https://onezion12344.github.io/ultimate-connect/>

![ULTIMATE CONNECT — the lab, a creature with five organ slots](docs/screenshot.png)

---

## Why this exists

The useful part is **PhoneClip**: getting a link you copied on your phone onto your
desktop, or getting a file from your phone to your desktop, without emailing it to
yourself. That is the actual job. The creature is the interface that makes the link
legible — you can see what is attached, what is listening, and what just happened.

The creature is the interface, not the product. When the two conflict, the bridge wins.

---

## Run it

No install step. Serve the folder over HTTP — `file://` works for most of the app
but browsers block camera, microphone and clipboard there, so a local server is the
honest path.

```bash
cd ultimate-connect
python3 tools/serve.py 8811     # or: npm run serve
```

`tools/serve.py` is a threaded static server. `python3 -m http.server` works for a
single tab but is single-threaded with a listen backlog of 5, so a phone and a
computer loading fourteen scripts at once get connection resets. The bundled server
raises the backlog and threads the requests, which is what the pairing test needs.

Then open **http://127.0.0.1:8811/index.html**.

### Same browser, fastest demo

1. Open the page. You are the **Brain**; a four-letter room code appears top right.
2. Click **DEMO LIMB**. A modal opens running a real limb over the real protocol.
3. Click **IT'S ALIVE**.

The demo limb is not a mock. It speaks the same message bus over a loopback
transport, so it exercises `hello` → `welcome` → telemetry → commands → receipts.

### Two tabs in one browser

Click **OPEN A LIMB**. The new tab joins the same room over `BroadcastChannel`.
Nothing to configure.

### Phone and computer, same network

There is no signalling server, so the two sides carry the connection by hand:

1. On the computer: **LINK → PAIR A PHONE OR TABLET → CREATE OFFER CODE**.
2. Get that code to the phone. Paste it into **PAIR WITH THE COMPUTER → ACCEPT OFFER**.
3. The phone produces an answer code. **COPY ANSWER**, then paste it back into the
   computer's **ACCEPT ANSWER**.
4. The phone appears in the limb list and its organ is grafted.

Both devices must be on the same LAN. There is no STUN and no TURN, so a link that
would need a relay will not form — that is the stated envelope, not a bug.

---

## Test it

The pure modules are tested with Node's built-in runner. No dependencies.

```bash
npm test            # 107 unit tests: protocol, reflexes, hand
npm run check       # syntax-check every file, then run the unit tests
```

Two browser suites drive real headless Chrome over the DevTools Protocol:

```bash
python3 tools/serve.py 8811 &     # they need the app served
npm run test:smoke                # boot, pair tabs, clipboard receipt, IT'S ALIVE
npm run test:pairing              # two isolated profiles: WebRTC only
```

`test:pairing` is the important one. It launches **two separate Chrome profiles**,
which have separate `BroadcastChannel` scopes, so the only way a message can cross is
the WebRTC data channel built from two hand-carried codes. It asserts that isolation
first, so the test cannot pass for the wrong reason.

Both suites exit non-zero on failure and are usable as a gate.

---

## What it does

| Organ | Real capability | Fallback when denied |
|---|---|---|
| **Hand** | Clipboard text and files both ways, with receipts | Visible copy buffer and a download link |
| **Eye** | Camera at 480 px JPEG, 6 fps, with brightness | Synthetic iris you can drive with a slider |
| **Ear** | Microphone RMS and peak at 10 Hz | **CLAP** button injects a synthetic peak |
| **Arm** | Device orientation and motion | Pointer pad and arrow keys |
| **Voice** | Speech synthesis plus a Web Audio growl | Local speakers on the Brain |
| **Pulse** | `navigator.vibrate` | The creature flashes |

### Hand (PhoneClip)

- **Text, both directions.** The receiving side copies to its clipboard automatically
  and confirms with a receipt. If the clipboard is blocked — permission, no gesture,
  insecure context — the text stays on screen with a **COPY** button and the sender is
  told it was `blocked`, not that it succeeded.
- **Files, both directions.** Up to 50 MiB, chunked at 16 KiB with backpressure, so a
  large file does not stall the channel and the progress bar actually moves. The
  receiver verifies the byte count against the offer and reports a size **mismatch**
  as a failure. A partial transfer is never shown as complete.

### Reflexes

Five built-ins, all toggleable and remembered:

| Rule | Fires when | Does |
|---|---|---|
| Startle | mic peak > 0.35 | roar: growl, pulse, eye flash (4 s cooldown) |
| Reach | \|tilt\| > 18° | the creature's arm moves to that side |
| Glow | brightness < 0.22 | the eyes glow |
| Laugh | shake > 14 | speaks "It's alive!" |
| Heartbeat | every 6 s with an organ attached | the creature pulses |

Plus a rule builder: pick a trigger, an action, and a threshold.

### IT'S ALIVE

One button, six seconds: thunder, eyes flash, arms rise, every attached voice grows,
every limb pulses, then the body settles. Works with no limb attached, using local
fallbacks, and reaches every limb that is.

---

## Design decisions worth knowing

**No server, ever.** Static files only, no third-party request at runtime. Pairing is
two codes pasted by hand rather than a signalling service.

**No QR in V1.** A QR encoder is a few hundred lines of Reed–Solomon. Copy-paste codes
are one tap on a phone and unambiguous, and that effort was better spent on the bridge.
This is a deliberate scope decision, not an omission.

**The receiver auto-accepts files.** A phone-to-computer bridge whose receiving side
must be supervised is not the product. The safety net is the size check and the
receipt.

**Degrade visibly.** Every capability has a working fallback, and a denied permission
is logged. A control that silently does nothing is a bug, so there is no such control.

**The demo speaks the real protocol.** A demo that bypasses the transport would prove
nothing about the transport.

**Classic scripts, no bundler.** ES modules are blocked by CORS on `file://`, so the
app uses plain `<script>` tags in a fixed order. The tests load those exact files into
a `vm` sandbox, so the code under test is byte-identical to the code the browser runs.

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
tests/                unit tests, loader, and two browser suites
.kiro/                spec, steering, hooks
```

---

## How this was built with Kiro

The work was done in slices, each ending with a syntax check and, where it produced
behaviour, a browser assertion. `.kiro/` is the record:

- **`.kiro/specs/ultimate-connect/`** — `requirements.md` (the brief decomposed into
  numbered requirements with acceptance items), `design.md` (architecture, protocol,
  failure modes, and the alternatives that were rejected), `tasks.md` (the slice plan
  and its outcome).
- **`.kiro/steering/`** — three documents that a future change should read first:
  `product.md` (what the product is and is not), `design.md` (the visual system and
  why each rule exists), `protocol.md` (envelope, limits, message table, and the two
  pairing rules that were learned the hard way).
- **`.kiro/hooks/dev-checks.json`** — runs `node --check` on a JavaScript file the
  moment it is saved, so a syntax error is caught where it was introduced.
- **`.kiro/hooks/devlog-on-stop.json`** — appends a dated line to `DEVLOG.md` when a
  session ends.

`DEVLOG.md` records what each slice changed and what broke, including the bugs the
browser tests found that reading the code would not have.

---

## About the name

"PhoneClip" is used here only as a plain description of what this does — clipboard
between phone and computer. There is no affiliation with, or derivation from, any
product of that name. The code, the creature, the protocol and the copy in this
repository were written for this project.

---

## Limits

- **Same LAN only** for cross-device pairing: no STUN, no TURN, by design.
- **Copy-paste pairing**, no QR.
- **Files are not persisted.** Receipts last for the session; bytes do not survive a
  reload.
- **Speech depends on the OS voices.** Where none exist, the growl stands in and the
  log says so.
- **iOS requires a tap** before audio or vibration will fire. The UI reports it rather
  than failing quietly.

---

MIT licensed. See `LICENSE`.
