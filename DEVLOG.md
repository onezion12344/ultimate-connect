# DEVLOG

Dated entries, newest last. Each entry records what changed and what broke, because
the second part is the part worth keeping.

---

## 2026-12-02

### Slice 1 — spec and tooling

Started from `docs/BRIEF.md` rather than from code. Wrote `requirements.md` as the
brief decomposed into numbered requirements, so every acceptance item has a home.
`design.md` carries the architecture and, more usefully, the rejected alternatives:
no QR, real SDP rather than a compressed dialect, auto-accept on inbound files.

Set up `.kiro/` first: three steering docs and two hooks. The hooks are `node
tools/dev-check.mjs` in two modes — syntax on save, DEVLOG append on stop. No
dependencies anywhere; the check runs on the Node the machine already has.

### Slice 2 — shell and creature

`index.html` and `styles.css` in one pass: the room palette, the two-column grid,
the SVG creature with five organ slots, and the control panels.

Two things learned here that are now rules in `design.md`:

- The creature needed a real state machine (`js/creature.js`) rather than CSS
  keyframes on hover. Reflexes fire in bursts, and a transient class has to be
  re-triggered by forcing a reflow or firing it twice in 300 ms does nothing.
- `[hidden] { display: none !important }` is not optional. Without it the limb page
  rendered the entire Brain shell above itself, because `.app { display: flex }`
  outranks the user-agent `[hidden]` rule.

### Slice 3 — protocol and transports

`protocol.js` is the only code that touches untrusted input, so `validate()` returns
`{ok, reason}` and never throws. Type registry is data; field validators are a
lookup, so adding a message type is one line plus a test.

`transport.js`: one interface, three implementations. Two decisions paid for
themselves immediately:

- `LoopbackTransport` delivers **asynchronously** and copies the message. A
  synchronous loopback is a function call pretending to be a wire, and it hides
  exactly the reentrancy bugs the real channel has.
- `Bus.drain()` and `Bus.yield()` are what make a 50 MiB file usable. Without them
  the progress bar does not paint and the channel's buffer grows without limit.

### Slice 4 — hand

`hand.js` splits into `createLedger()` (state, no DOM) and `mountUI()` (DOM, no
state), so the same panel serves the Brain, the Limb page and the Demo Limb.

Receipts are the design, not a detail. `command:clipboard` carries a `receiptId`,
and the answer comes back as `auto` / `manual` / `blocked` / `failed`. A blocked
clipboard keeps the text visible with a COPY button and tells the sender it was
blocked. The alternative — a silent catch — would have made the product look broken
in a way nobody could diagnose.

### Slice 5 — pairing

Non-trickle ICE: each side waits for gathering to finish so one paste per side is
enough. `compactSdp` strips only `a=ice-options:` lines; anything more risks a
rejection that looks like a network failure.

**Bug found by the browser test, not by reading code.** Two isolated profiles failed
with "code is damaged". The decoder built a byte array with `B64.indexOf(ch)` where
`ch` could be past the end of an unpadded string — and `String.indexOf("")` is `0`,
not `-1`. So the final short group emitted a phantom `\u0000` and JSON parsing died
at offset 659. Every pairing code was affected, because padding is stripped to keep
the codes copyable. Fixed by guarding the index explicitly in both `rtc.js` and
`hand.js`; there is now a unit test at every length mod 3 that would have caught it.

### Slice 6 — organs and reflexes

`organs.js` wraps six capabilities, each with a fallback that is a real control and
not a dead button.

Two fixes after looking at it running:

- **The demo eye was a grey box.** `Eye.syntheticFrame` now draws a synthetic iris
  whose opening tracks brightness, with radial streaks and an instrument trace, and
  it takes a phase so the demo feed moves. Same code path the fallback uses on a
  device with no camera.
- **`navigator.vibrate` logged a policy error** whenever a reflex fired without a
  user gesture, which is most of the time. Chrome refuses silently and logs. The
  Pulse organ now checks `navigator.userActivation.hasBeenActive` first and reports
  the flash fallback instead of making a call guaranteed to be blocked.

### Slice 7 — tests and docs

107 unit tests across `protocol`, `reflexes` and `hand`, plus two browser suites.

The loader (`tests/_load.mjs`) evaluates the **real** script files in a `vm` context.
That is the only honest way to test a no-build app: a copied module would let the
tests pass while the shipped code breaks. It cost two adjustments — arrays created
inside the vm have a different `Array.prototype`, so assertions re-home them with
`Array.from`, which is a test-harness concern and not a code defect.

Browser suites:

- `smoke.mjs` — boot with zero console errors, a limb tab pairing over
  `BroadcastChannel`, a clipboard receipt, IT'S ALIVE running and releasing.
- `pairing.mjs` — two separate Chrome profiles. It asserts first that
  `BroadcastChannel` does **not** cross them, so a pass cannot be a false positive:
  if a message arrives at all, WebRTC carried it.

### UX fixes after QA

- **The demo limb was a corner drawer** and covered REFLEXES and LAB LOG on a laptop.
  Now a modal: full backdrop, centred card, Escape and click-out dismiss, focus moved
  in. `design.md` records that a floating panel over the control column is not to
  come back.
- **Pairing was below the hand panel** on the phone. An unpaired limb is inert, so the
  way to pair it now comes first, directly under the organ heading. The pairing test
  asserts the limb page does not overflow at 390 px, because a control pushed
  off-screen is unusable however it looks.

### State at end of session

```
node --check   12 modules + tools + tests        clean
npm test       107 unit tests                    passing
npm run test:smoke   boot, pair, clipboard, alive passing
npm run test:pairing cross-profile WebRTC pair    passing
```

Known limits, also in `README.md`: same-LAN only, no QR, files not persisted across a
reload, speech quality is whatever the OS provides.

---

## 2026-12-02 — later the same day

### Two bugs the browser found that reading the code would not have

Both were found by re-running the browser suites after the last change, which is the
argument for having them.

**1. The bus forwarded one argument where the app expected two.**

`Bus` calls listeners as `fn(msg, transport)`, but `BrainApp` registered
`function (msg) { self.onMessage(msg); }` — dropping the transport. Every limb in the
list therefore printed `?` for its wire, and the operator could not tell a tab that
would survive a refresh from a phone that would walk out of the room. The pairing test
caught it because it asserts `transport === "rtc"`.

The fix is one line, but the lesson is that a widened callback signature is a silent
break: nothing throws, the value is just `undefined`.

**2. `ThreadingHTTPServer` defaults its listen backlog to 5.**

The pairing test failed with `ERR_CONNECTION_RESET` on `js/creature.js` and
`js/organs.js` — different scripts each run, which is the signature of a race rather
than a missing file. Chrome opens about six parallel connections per host and the page
loads fourteen scripts, so the sixth is refused by the kernel. One tab mostly gets
away with it; two browsers hit it every time.

`tools/serve.py` now subclasses `ThreadingHTTPServer` with `request_queue_size = 128`.
Twelve parallel requests to the same file all return 200. Without this the README's
pairing instructions would have failed for the user at exactly the step that matters.

This one is worth recording because it looks like an application bug and is not: the
page is fine, the server was the defect. `python3 -m http.server` has the same limit
and is no longer what the docs recommend.

**3. The hand was gated behind the organ modules.**

While chasing the resets, `LimbApp.startOrgan` turned out to return early when
`UC.organs` was missing — before `startHand()` ran. So a failed `organs.js` load took
down the clipboard and file transfer, which is the entire product, for a limb that only
needed the hand. The hand now starts first and independently, and the organ switch is
skipped with a log line if the modules never arrived.

### A test that was wrong, not the code

The isolation assertion in `pairing.mjs` originally demanded that the phone's probe
channel hear *nothing*. It heard the phone's own `hello` — correct behaviour, since the
probe runs inside the phone's own profile. The assertion now checks the thing that
actually matters: **no message from the Brain reaches the phone's profile.** If one
did, the pairing paths below it would prove nothing about WebRTC.

### State at end of session

```
node tools/dev-check.mjs     15 files syntax-clean, 107/107 unit tests
node tests/smoke.mjs         18/18 assertions, zero console errors
node tests/pairing.mjs       28/28 assertions, two isolated profiles, WebRTC only
```
- session ended
- session ended
- session ended
- session ended
- session ended
- session ended

## 2026-12-04

- 2026-12-04 — session ended
- session ended
- session ended

- 2026-12-04 — frankenstein-polish spec written (Kiro CLI). Requirements, design and tasks for the final Kiroween round now exist under `.kiro/specs/frankenstein-polish/`, bound to the art direction in `.kiro-task.md` (lab palette, operating table creature, 600 ms connect moment, 44 px targets, QR only when the link fits, property tests without a new dependency). No code was touched; the next task is to commit and then start with the design tokens.
- session ended
- 2026-12-04 — lab look pass 1: palette, type, brass plates, layout (Kiro CLI)
- session ended
- 2026-12-04 — the creature on the operating table, Tesla coils and the connect moment (Kiro CLI)
- session ended
- 2026-12-04 — first-run guide, QR pairing, camera answer scan, plain-English errors (Kiro CLI)
- 2026-12-04 — organ plates on the Brain: Eye, Voice, Nerve, Ping (Kiro CLI)
- session ended
- 2026-12-04 — limb and demo limb answer every organ (Kiro CLI)
- 2026-12-04 — link chip states, reflex remove buttons, header button, one label style (Kiro CLI)
- 2026-12-04 — story page: hero, film, organs, pairing, two bodies, Built with Kiro (Kiro CLI)
- session ended

## Dead-control audit, 2026-12-04

Loop: `grep -o -E 'id="btn-[a-z-]+"' index.html` for the id list, then
`grep -c "\"<id>\"" js/*.js app.js` summed per id. Hit count per control:

```
btn-alive            1
btn-demo             3
btn-eye-snap         2
btn-guide            1
btn-guide-dismiss    1
btn-nerve            2
btn-open-limb        1
btn-ping-buzz        2
btn-ping-flash       2
btn-qr-close         1
btn-qr-large         2
btn-reset            1
btn-rtc-accept       2
btn-rtc-copy-link    1
btn-rtc-copy-offer   1
btn-rtc-offer        4
btn-rtc-scan         1
btn-voice            2
```

No id came back with zero hits, so nothing in `index.html` is an unwired control and no
`disabled` / "(coming soon)" label was needed. The two ids new in this commit —
`btn-qr-large` and `btn-qr-close` — landed wired in the same change, which is why they
show 1 and 2 rather than 0.

Fixed: added the monitor-size pairing QR (`SHOW LARGE QR` -> `<dialog id="qr-dialog">`,
closed by CLOSE, Escape or `clearOfferQr`), and found no dead controls to repair.
- session ended

- 2026-12-04 — creature polish: arms hang to the hands, seam ticks are straight, every organ a live limb serves lights its slot, large QR fits one screen (Kiro CLI; the session hit its time budget before committing, so the supervisor ran the gates and committed its diff unchanged)
- 2026-12-04 — pairing suite fixed on VPN hosts: without camera/mic permission Chrome gathers ICE only on the default-route interface, which on a VPN machine is the tunnel, so the two profiles never met. The harness now grants the permission, and the suite passes (supervisor, diagnosed with a one-tab loopback probe).
- 2026-12-04 — link errors name the VPN case: pause it, or allow the camera once (Kiro CLI)
- 2026-12-04 — native CI: two strings referenced by an orphan screen-time accessibility XML were missing from the grafted strings.xml, so resource linking failed. Added them in English, stating the service is not registered (supervisor).
- 2026-12-04 — native build: the grafted sources included the screen-time plugin but not its Config accessors or the ML Kit text-recognition dependency, so javac failed. Added both, matching the app the phone runs; `compileReleaseJavaWithJavac` passes locally on JDK 21 (supervisor).
- 2026-12-04 — story page creature matches the polished lab creature (Kiro CLI)
- 2026-12-04 — VPN ON? ALLOW CAMERA FIRST on both sides of pairing, so the VPN hint is something a person can press (Kiro CLI)
- 2026-12-04 — the phone waits up to five minutes for the answer to be carried back, and a late answer still pairs (found on a real phone; Kiro CLI wrote the change, the session hit its time budget, the supervisor ran the gates and committed it unchanged)
- 2026-12-05 — renamed the product to OneZion Connect everywhere a person reads it; the repo slug, URLs and code identifiers stay `ultimate-connect` / `UC` (owner decision; Kiro CLI)
- 2026-12-05 — Patchwork reskin of the story page (Kiro)
- 2026-12-05 — Patchwork reskin of the lab and limb pages (Kiro)
  Gates run in this session (the sandbox blocks `npm`, Chrome and loopback HTTP, so the unit command and the lint command stand in for `npm test` and `npm run check`):
  - `node --test tests/protocol.test.mjs tests/protocol.pbt.test.mjs tests/reflexes.test.mjs tests/hand.test.mjs tests/creature.test.mjs` -> `ℹ tests 130`, `ℹ pass 130`, `ℹ fail 0`
  - `node tools/dev-check.mjs` -> `syntax: 15 files ok`, `tests: ok`, `dev-check: all green`
  Not run here, left to the orchestrator: `tests/smoke.mjs`, `tests/pairing.mjs` and the `dshot.mjs` preview. The layout, the 44 px camera button, the 390 px no-overflow check and the QR margin are therefore unverified in a browser.
  Notes: `story.css` still reads `--bg-lo`, `--brass-a`, `--brass-b`, `--ink-on-brass`, so those stay as aliases in `:root`. `js/limb.js` gained one line, `data-organ` on the limb root, so the stylesheet can colour the organ's patch. `--ink-2` is under 4.5:1 on lilac, sky and rose, so quiet text on those three patches uses `--ink`.
- Patchwork polish: header type, organ grid, alive pill, calm limb plate, app icon and manifest (Kiro)
- Patchwork limb page: the answer caption text ("Hold this up to the computer's camera. If its camera cannot read it, press COPY ANSWER and paste it there.") is set in js/limb.js (line ~1013, and the markup at ~759), outside the files this pass could edit, so only its 15px size, its position above the answer box and the disabled-button look were done in CSS (Kiro)- 2026-12-05 Limb pairing caption now names the fallback (COPY ANSWER) (orchestrator).
- Limb: the pairing plate folds once attached, with PAIR AGAIN (Kiro)
- Native: notification feed plugin adapted from Phone-MCP (MIT), off by default, OTP-safe (Kiro)
## 2026-12-05

- 2026-12-05 — Landing page now leads with the native apps; the browser version is the demo (orchestrator brief)
