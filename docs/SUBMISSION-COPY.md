# Kiroween 2026 — submission copy (draft)

## Project name
ULTIMATE CONNECT

## Elevator pitch (one line, ≤200 chars)
Phone and computer, stitched into one body from a web page: clipboard, files, camera and links across devices — no app, no account, no server.

## Category
Frankenstein — *Stitch together a chimera of technologies into one app.*

## Inspiration
Our own app, OneZion Connect (PhoneClip), already bridges an Android phone and a Mac:
photos land in the clipboard, files go both ways. But it needs an Android app and a macOS
app, so it only works inside one ecosystem, and only if both apps are installed. The web
already has every part we need — WebRTC, the Clipboard API, the File API, cameras,
vibration — but they were never stitched together. Ultimate Connect is that creature: a
Frankenstein body assembled from browser APIs, where the phone is a hand, an eye and a
voice for the computer, and the computer is the brain.

## What it does
- **Pair without a server.** The computer generates a copyable pairing code; the phone
  pastes it and produces an answer code. Both sides exchange SDP by hand and open a WebRTC
  data channel. No signaling server, no account, no install, no third-party network request.
  (QR display is planned but not in V1; the current build is copy-paste only.)
- **Hand.** Send clipboard text and files both ways with a visible receipt and progress;
  a blocked clipboard degrades to a one-click copy button.
- **Eye.** The phone camera becomes the computer's camera (frames over the data channel),
  with a snapshot button.
- **Voice / Link / Ping.** Speak a line on the other device, open a URL there, or vibrate
  and flash it to find it.
- **The lab.** A Frankenstein operating theatre where every capability is an organ grafted
  onto a creature. It breathes when connected, reacts when reflexes fire, and comes alive
  when the link is established.
- **Reflexes.** A small trigger→action engine (loud sound → roar, tilt → arm, darkness →
  glowing eyes, shake → laugh) makes the two devices feel like one body.
- **Demo Limb.** A simulated limb inside the Brain tab, so a judge with one tab can see
  every organ work without granting a permission.

## How we built it
Vanilla HTML/CSS/JS, no framework, no bundler, no build step, no external assets. The
transport is a WebRTC data channel with a manual offer/answer handshake (host ICE
candidates only, same LAN); same-browser tabs use BroadcastChannel for an instant demo.
The creature is SVG + CSS, the sound is Web Audio synthesis, persistence is localStorage.
The reflex engine and protocol validation are pure functions with node tests.

Built with Kiro CLI. The `.kiro/` directory at the repo root holds:

- **Spec** — `.kiro/specs/ultimate-connect/requirements.md`, `design.md` and `tasks.md`,
  written before coding began. Requirements are numbered with acceptance criteria tied to
  the brief. `tasks.md` tracks each slice from shell to tests with a checkbox per task.
- **Steering** — three documents that guide Kiro work in the repository:
  `product.md` (what the product is, the hard constraints, V1 non-goals),
  `design.md` (the visual system: palette, typography, two-column layout, creature
  animation rules, the modal rule that stops a drawer from blocking the control column,
  phone-limb layout requirements, accessibility attributes), and
  `protocol.md` (the message envelope, all 24 message types with payloads, size limits,
  the base64url decoder bug that was learned the hard way, the file-transfer sequence, and
  the rule about not re-encoding SDP). These documents kept the AI from regressing a
  decision that had already been made: that the demo modal must be centred and not a
  corner drawer, that `String.indexOf("")` returns `0` rather than `−1`, that the demo
  transport must use the real message bus over a loopback.
- **Hooks** — `.kiro/hooks/dev-checks.json` configures a JavaScript syntax check on
  file save, and `.kiro/hooks/devlog-on-stop.json` configures a development-log entry
  on stop. In the recorded evidence, Kiro CLI reads `protocol.md` and directly runs
  `node tools/dev-check.mjs`: 15 syntax checks and 107 unit tests pass. The sanitized
  replay shows that execution, not an automatic hook firing.

The app was built in Kiro CLI sessions, slice by slice (spec → shell → protocol →
hand → pairing → organs and reflexes → tests and docs), with the spec and steering as the
contract that each slice had to satisfy before the next one started.

## Challenges
Serverless pairing is the hard part: WebRTC wants a signaling server, and the whole point
is to have none. We compress the offer/answer into a copyable code and keep ICE to host
candidates so the same LAN is enough. Clipboard writes need a user gesture, so the UI
treats copying as a first-class action instead of pretending it is automatic. File
transfer needs chunking and backpressure so a 20 MB photo does not freeze the tab.

Two bugs were found by the browser regression tests that reading the code would not have
caught:

**Pairing code corruption.** The base64url decoder used `B64.indexOf(ch)` where `ch` could
be past the end of an unpadded string. `String.indexOf("")` returns `0` rather than `−1`,
so the final short group emitted a phantom NUL byte and JSON parsing died at offset 659.
Every pairing code was affected, because padding is stripped to keep the codes short. Fixed
by guarding the index explicitly in `rtc.js` and `hand.js`; there is now a unit test at
every length mod 3.

**Server listen backlog.** The cross-profile pairing test failed with `ERR_CONNECTION_RESET`
on different script files each run — the signature of a race rather than a missing file.
The resets occurred with the default local development server under parallel script
loads. `tools/serve.py` raises the listen backlog to 128. The README now points to the
project server for local testing; this does not change the WebRTC protocol.

**Demo Limb layout.** The Demo Limb was originally a corner drawer and covered REFLEXES and
LAB LOG on a laptop screen. It is now a full-viewport modal: backdrop, centred card, Escape
and click-out dismiss, focus moved in. The `design.md` steering document records that a
floating panel over the control column must not come back; a future Kiro session will read
that before touching the layout.

**Pairing panel position.** On the phone, pairing was listed below the hand controls. An
unpaired limb cannot do anything, so pairing now comes first. The browser test asserts
`scrollWidth <= innerWidth` at 390 px viewport width to prevent a control from being pushed
off-screen invisibly.

**Focus recovery and ARIA.** The demo modal moves focus into the card on open and returns it
on close. The lab log and pairing status have `aria-live` regions; toggles carry
`aria-pressed`; the modal has `aria-modal`; a `role="status"` region reports pairing
outcomes. These are present in the working-tree code; the pairing test checks the host
answer field and the `role="status"` region.

## What we learned
The pairing *is* the product. People will forgive a clunky first pairing if the second use
is instant; they will not forgive an install. And a visible body — a creature that breathes
when the link is up — makes an invisible data channel legible.

The steering documents earned their keep. When a later Kiro session tried to rearrange the
layout, `design.md` already said the demo modal must be a centred card, not a drawer. When
the protocol changed, `protocol.md` already carried the note about `String.indexOf("")`.
The spec and steering give each development pass a stable reference. The recorded CLI
check shows one concrete use of that workflow; it does not establish what every session
loaded automatically.

## What's tested and what's planned

**Tested and passing in this working tree:**

- 107 unit tests across protocol validation, reflex evaluation, and hand ledger logic
  (`npm test`, pure Node, no browser required)
- `tests/smoke.mjs` — headless Chrome: clean boot with zero console errors, BroadcastChannel
  pairing, clipboard receipt round-trip, IT'S ALIVE sequence (18/18 assertions)
- `tests/pairing.mjs` — two isolated Chrome profiles: asserts BroadcastChannel does *not*
  cross profiles (so a pass cannot be a false positive), then verifies WebRTC carries the
  `hello`/`welcome` handshake and the transport is reported as `"rtc"`; also checks the
  host answer field and the `role="status"` pairing region (28/28 assertions)
- Syntax check clean on all 15 JS files (`node tools/dev-check.mjs`)

**Planned for V1 but not yet implemented:**

- QR code display for the pairing offer (copy-paste only in the current build)
- Multi-device mesh (one brain, multiple simultaneous limbs over WebRTC)
- PWA install manifest

## What's next
Audio streaming (phone as a wireless microphone), multi-device mesh, PWA install, and a
QR-only handshake for phones without a keyboard.

## Built with
javascript, webrtc, broadcastchannel, web-audio-api, canvas, svg, clipboard-api, file-api, kiro

## Disclosure
Inspired by our pre-existing app OneZion Connect / PhoneClip (Android + macOS). No code
from it is reused; only the product idea and the protocol lessons. All Ultimate Connect
code was written during the Kiroween 2026 submission period.
