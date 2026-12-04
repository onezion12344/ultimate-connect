# Devpost submission copy

Final text for every field, in the order the form asks for it. Character counts are
measured, not estimated.

---

## Project name

OneZion Connect

---

## Elevator pitch

A phone and a computer, stitched into one creature from a web page: clipboard, files,
camera and links across devices. No server, no install, no account.

*(153 characters.)*

---

## Category

**Frankenstein** — stitch together a chimera of technologies into one app.

---

## Inspiration

We already had a phone-to-Mac app of our own, now the native body of OneZion Connect. It
works, and it needs an Android app and a macOS app installed before it does anything. That
install step is where the product dies for anyone who is not us.

The web already has every part we were installing: WebRTC for a direct link, the Clipboard
API, the File API, a camera, speech synthesis, vibration, motion sensors. None of it was
ever stitched into one body, so the parts sat there being separate.

So we stitched them. The computer tab became the **Brain**, the phone tab became a
**Limb**, and the two were joined by a data channel with no server on either end. A
clipboard bridge is the honest utility underneath; the operating-theatre shell around it is
there because an invisible data channel is impossible to look at, and a creature that
breathes when the link is up is not.

---

## What it does

**Pairs with no server.** The computer draws an offer code as text and as a QR. The phone
scans the QR with its camera, or the code is pasted by hand; the phone produces an answer
code, which goes back the same two ways. Both sides gather ICE candidates before showing
the code, so one carried code per side is enough. No signalling service, no account, no
install, no third-party request at runtime. Two tabs in one browser pair instantly over
`BroadcastChannel` without either step.

**The organs**, grafted onto the creature and visible in its slot row:

| Organ | What it does |
|---|---|
| **Hand** | Clipboard text and files in both directions, with a receipt per transfer and a progress bar per file |
| **Eye** | The phone's camera streams to the computer at 480 px, 6 fps, and can take a snapshot on command |
| **Voice** | The phone speaks a line, through the phone's own speakers |
| **Nerve** | Sends a URL from one body to the other and opens it there — `http(s)` only, enforced in the validator |
| **Ping** | Buzzes and flashes the phone, so you can find it |
| **Reflexes** | A trigger→action engine: sound, tilt, darkness, shake, or a timer fires an action on the other device |
| **Demo Limb** | A real limb running over a loopback bus inside the Brain tab, so a judge with one tab can exercise every organ |

**Degrades visibly.** Every capability has a fallback and every denied permission is
reported in the UI and the lab log. A blocked clipboard leaves the text on screen with a
COPY button and tells the sender `blocked` — it does not claim success. A blocked camera
degrades to a paste field. A file whose byte count does not match the offer is reported as
a **size mismatch**, never rounded up to complete.

**Speaks the real protocol, always.** The Demo Limb is not a mock. It runs the same message
bus over a loopback transport, so `hello` → `welcome` → telemetry → commands → receipts all
execute the same code a real phone would.

---

## How we built it

**Stack.** Vanilla HTML, CSS and ES5-style JavaScript. No framework, no bundler, no build
step, no dependencies, no CDN, no external font or image. Sound is Web Audio synthesis; the
creature is SVG animated by class toggles; persistence is `localStorage`. Classic
`<script>` tags in a fixed order, because ES modules are blocked by CORS on `file://`.

**The link.** One envelope for every message, one registry of types, one validator.
`validate()` never throws: inbound data is untrusted, and a malformed message is dropped,
counted and logged rather than allowed to break a listener. Every numeric field is bounded;
`command:link` accepts only `http(s)` so a message cannot smuggle `javascript:` into
`window.open`. Three transports behind one interface — `BroadcastChannel`, a loopback pair,
and an `RTCDataChannel` wrapper. Files move as `offer → accept → chunk × N → done →
receipt`, 16 KiB per chunk with a drain every 32, and the receiver verifies the byte count
before it declares success.

**Pairing.** Non-trickle ICE: each side waits for gathering to finish (2.5 s cap) and
prints one code. The QR is drawn over the same code text that sits in the field beside it,
so a camera failure costs nothing.

**Testing.** Node's built-in runner for the pure modules — protocol, reflexes, the transfer
ledger — plus property-based tests over the protocol and the pairing codec. Two browser
suites drive real headless Chrome over the DevTools Protocol, with no Puppeteer: one for
boot and the same-browser path, one that runs **two isolated Chrome profiles** so the only
route a message can take is the WebRTC channel built from two carried codes.

---

## How we used Kiro

- **`.kiro/specs/ultimate-connect/`** — the first build, 2026-12-02: `requirements.md`,
  `design.md`, `tasks.md`.
- **`.kiro/specs/frankenstein-polish/`** — this round: requirements in EARS form, a
  design, and tasks ticked as they landed.
- **Steering** — `.kiro/steering/product.md` (what the product is and is not),
  `.kiro/steering/design.md` (the visual system and why each rule exists),
  `.kiro/steering/protocol.md` (envelope, limits, message table),
  `.kiro/steering/tech.md` (the stack and the rules that keep it that stack),
  `.kiro/steering/structure.md` (the file map and where a new organ goes).
- **Hooks** — `.kiro/hooks/dev-checks.json` (syntax check on save),
  `.kiro/hooks/devlog-on-stop.json` (a dated DEVLOG line when a session ends),
  `.kiro/hooks/test-on-save.json` (the unit suite when a file under `js/` or `tests/` is
  saved).
- **A custom agent** — `.kiro/agents/lab-reviewer.json` with
  `.kiro/agents/lab-reviewer.md`: a read-only reviewer that checks a diff for
  accessibility, protocol safety and test coverage, and writes nothing.
- **Property-based tests** — `tests/protocol.pbt.test.mjs`.
- **This final round** ran as Kiro CLI sessions, headless with `--no-interactive`, on DeepSeek V4.1 Flash and, for the Patchwork redesign and the notification feed, Claude Sonnet 5.5, both through a local model gateway, one task brief per session. An orchestrating agent outside Kiro prepared the briefs, ran the two headless-Chrome suites outside
  Kiro's shell sandbox (which blocks network, even localhost) and reviewed the screenshots.
  Kiro wrote the specs and almost all of the code, tests and docs. A handful of commits came from the orchestrator instead (merges, the pairing harness's permission fix, the README screenshots, and committing one Kiro diff whose session hit its time budget), and `DEVLOG.md` labels each one.

---

## Challenges

**Serverless pairing is the hard part.** WebRTC assumes a signalling server, and the whole
product is the absence of one. Compressing an offer and an answer into a code a person can
carry — without re-encoding the SDP, which makes `setRemoteDescription` reject the code in a
way that is indistinguishable from a network failure — took longer than the rest of the
transport.

**Two bugs that only a browser could find.** The base64url decoder used
`B64.indexOf(ch)` where `ch` could be indexed past the end of an unpadded string.
`String.indexOf("")` returns `0`, not `−1`, so the final short group emitted a phantom NUL
byte and every pairing code died at the same offset. Both decoders now guard the index
explicitly, with a unit test at every length mod 3. Separately, the cross-profile pairing
test failed with `ERR_CONNECTION_RESET` on different script files each run — a race, not a
missing file. The default dev server has a listen backlog of 5; `tools/serve.py` raises it
to 128 and threads the requests.

**A layout that hid the product.** The Demo Limb started as a corner drawer, and on a
laptop it covered REFLEXES and LAB LOG — the two panels a judge reads. It is a modal now,
with a backdrop, Escape and click-out dismiss, and focus moved into the card.
`.kiro/steering/design.md` records that a floating panel over the control column must not
come back, so a later session reads that before touching the layout. On the phone, pairing
moved **above** the organ controls: an unpaired limb is inert, so the way to pair it comes
first. A test asserts `scrollWidth <= innerWidth` at 390 px so no control can be pushed
off-screen invisibly.

**One capability took down the product.** `LimbApp.startOrgan` returned early when the
organ modules were missing — before `startHand()` ran — so one failed script load took the
clipboard and file transfer with it, which is the entire utility, for a limb that only
needed the hand. The hand now starts first and independently.

---

## Accomplishments

- A phone and a computer paired over WebRTC with **zero infrastructure**: no signalling
  server, no STUN, no TURN, no account, no analytics, no request to anything we do not
  serve.
- Clipboard text and files moving **both ways with honest receipts** — `auto`, `manual` or
  `blocked` on the clipboard, and a byte-count check on every file that reports a mismatch
  as failure.
- A protocol with a single trust boundary, `validate()`, that never throws and bounds every
  numeric field.
- A demo that runs the real bus over a loopback transport, so a judge with one tab exercises
  the same code a phone would.
- Test coverage where it matters: property-based tests over the protocol and codec, and a
  browser suite that proves the WebRTC path by first proving the same-browser path cannot
  cross between two isolated profiles.
- A second body: `native/` carries the same product idea into an Android app and a macOS
  menu-bar app, where a phone photo lands on the Mac clipboard in a second or two.

---

## What we learned

**The pairing is the product.** A clunky second use is forgivable; an install is not. Every
gram of complexity we moved out of pairing was worth more than a feature.

**A trust boundary has to be one function.** Collapsing all inbound handling into
`validate()` — never throwing, bounding every number, tolerating unknown keys so a newer
peer cannot break an older one — is what made it safe to add message types late without
re-auditing the app.

**Steering documents are how an AI stops regressing a decision.** The modal, the pairing
order, the `String.indexOf("")` guard, the SDP rule: each is written down where the next
session reads it before touching the file. Without that, a plausible-looking refactor
undoes a fix nobody remembers making.

**A browser test earns its keep by asserting the negative.** The pairing suite first proves
that `BroadcastChannel` does *not* cross two isolated profiles. Without that assertion the
suite could pass while WebRTC was broken, which is worse than no test.

---

## What's next

- Audio the other way: the phone as a wireless microphone for the computer.
- A mesh — one Brain, several limbs at once.
- A PWA manifest, so the limb can be added to a home screen and opened without a URL bar.
- The native body's on-device model and read-only MCP server brought to the web body, so an
  agent can read what the creature senses.

---

## Built with

`javascript` · `html` · `css` · `webrtc` · `broadcastchannel` · `web-audio-api` ·
`clipboard-api` · `file-api` · `media-devices` · `svg` · `node-test` · `chrome-devtools-protocol` ·
`kiro` · `android` · `java` · `swift` · `appkit`

---

## Try it out

- **Live demo** — <https://onezion12344.github.io/ultimate-connect/>
- **Repository** — <https://github.com/onezion12344/ultimate-connect>
- **Video** — <https://youtu.be/4WtjAogANps>

---

## Disclosure

OneZion Connect has two bodies. `native/` is the native body, an Android app and a macOS
menu-bar app: our own code, written 2026-11-20 to 2026-12-04 inside the submission period,
mostly with other coding tools before this repository existed. Kiro grafted it in, wrote its
English README and architecture notes and fixed its CI.

The web body (`index.html`, `app.js`, `styles.css`, `js/`, `tests/`, `tools/` and the
`.kiro/` record) is the Kiro build. Judges should read the web body as the Kiro build and
`native/` as the chimera's second half: the body the two devices carried before this
project stitched them into one.

`native/android` also adapts one open-source file: the notification listener from Phone-MCP (https://github.com/Mirochill/Phone-MCP, MIT, Copyright (c) 2026 Mirochill), made read-only and filtered so verification codes never leave the phone. The licence and the list of adapted files are in `native/android/THIRD_PARTY_NOTICES.md`.
