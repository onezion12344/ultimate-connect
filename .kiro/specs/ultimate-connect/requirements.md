# ULTIMATE CONNECT — Requirements (V1)

**Pitch.** ULTIMATE CONNECT is a serverless web page that stitches a phone and a computer
into one body. The computer tab is the **Brain**, the phone/tablet tab is a **Limb**.
Once grafted the two act as one creature: clipboard and files cross the link (the
PhoneClip core), the phone camera becomes the computer's eye, and pure **reflex rules**
make the body react as a single organism.

**Species.** Serverless, static, zero-dependency, zero-build. Classic `<script>` tags only
(no ES modules) so it also runs from `file://`. No CDN, no external fonts/images/audio;
all sound is synthesised with Web Audio, all art is CSS/SVG drawn in this repo.

**Authoritative acceptance list:** `docs/BRIEF.md` §7 (items A1–A13 below).
Requirements are the traceable decomposition of that list.

---

## R1 — Two roles in one page

A single `index.html` serves both roles.

- Opening `index.html` boots the **Brain** lab shell with a breathing creature.
- Opening `index.html?limb=1#room=CODE` boots the **Limb** UI for that room.
- The Brain owns a 4-letter room code (A–Z), persisted in `localStorage` and mirrored
  into the URL hash, so a reload rejoins the same room.

**AC.** `A1` No console errors on load; creature is animating. `A2` "OPEN A LIMB"
opens a second tab that pairs by room code with no manual step.

## R2 — Transport-agnostic message bus

Every message is an envelope `{v:1, id?, room, from, to, type, ts, payload}` and every
inbound message is validated before use. Invalid messages are dropped, never thrown.

- Same-browser tabs: `BroadcastChannel("ultimate-connect:" + room)`.
- Cross-device: WebRTC data channel (R6).
- The Brain's **Demo Limb** uses an in-process loopback transport that speaks the exact
  same protocol, so one tab can demonstrate the whole system.

**AC.** `A2` Tabs pair via BroadcastChannel. `A7` Demo Limb drives every organ with no
permissions. `A11` Zero third-party origin requests.

## R3 — Limb lifecycle

Limb → `hello` (organ + capabilities) → Brain `welcome` (limb id + assigned organ) →
Limb streams `telemetry:*` → `bye` on unload. The Brain reaps a limb that has been
silent for 12 s and marks it stale in the limb list.

**AC.** Limb list shows organ, transport, last-seen age; closing the limb tab removes it
within one second (`bye`) or 12 s (timeout).

## R4 — Hand: clipboard text both ways, with receipts

- Each side can send a line of text to the other.
- Receiving side attempts `navigator.clipboard.writeText`; on success it reports
  `clipboard:receipt {ok:true, mode:"auto"}`.
- If the clipboard is blocked (permission, no user gesture, insecure context) the text is
  shown in a visible buffer with a one-click **COPY** button and the failure is logged —
  a blocked clipboard degrades **visibly**, never silently.
- Sender shows a receipt: pending → `copied on the other side` / `copied by hand` /
  `failed`. Every receipt is timestamped and persisted in the transfer list for the
  session.

**AC.** `A3` Text sent from either side appears on the other; receipt is visible in both
directions; blocking the clipboard produces the COPY fallback and a `blocked` receipt.

## R5 — Hand: file transfer with progress and size check

- Pick or drag a file (≤ 50 MB) on either side; it downloads on the other side.
- Chunked at 16 KiB, base64, with backpressure (`bufferedAmount` for WebRTC, paced
  yielding for BroadcastChannel).
- The receiver reassembles, verifies byte count against the offered size, then saves.
- Both sides show progress (`sent`/`received` of total) and a final receipt that states
  whether the size check passed.

**AC.** `A4` A dropped file crosses the link, shows progress, downloads, and the receipt
reports a matching size. A truncated transfer reports `size mismatch`, not success.

## R6 — Cross-device pairing: manual WebRTC handshake

- No STUN, no TURN, no signalling server, no third-party request.
- Brain creates an offer (SDP with gathered host candidates), shows it as a copyable
  code; the phone pastes it, produces an answer code; the computer pastes the answer
  back. The data channel opens and the same bus carries the same protocol.
- The offered code carries the room and the sender id, so the Limb adopts the Brain's
  room on paste.
- Pairing errors (bad code, mismatched room, ICE failure) are reported in plain language
  with a retry path.

**AC.** `A5` A phone browser and a computer browser on the same LAN connect by copy-paste
and the phone appears as a live limb. Same-browser tabs remain the fastest demo path.
QR is optional and **not** in V1 (copy-paste only).

## R7 — Organs, real and with fallbacks

| Organ | Real capability | Fallback (never a dead button) |
|---|---|---|
| Hand | clipboard + files | on-screen text buffer + download link |
| Eye | `getUserMedia({video})`, 480 px JPEG @ 6 fps + brightness | "glass eye" animation + brightness slider |
| Ear | `getUserMedia({audio})`, RMS/peak @ 10 Hz | CLAP button injecting a synthetic peak |
| Arm | `DeviceOrientation`/`DeviceMotion` | pointer/touch pad + arrow keys |
| Voice | `speechSynthesis` + Web Audio | Brain-local speaker |
| Pulse | `navigator.vibrate` | visual flash on the creature |

**AC.** `A6` Each organ works with real permission on at least one device and shows its
fallback when denied; camera frames reach the Brain. `A7` Demo Limb exercises all organs.

## R8 — Reflex engine

`evaluate(rules, event, state) -> [{ruleId, action, payload}]` is a pure function in
`js/reflexes.js`, unit-tested with `node --test`. Built-ins, all toggleable and persisted:

1. **Startle** — mic peak > 0.35 → roar (voice growl + pulse + eye flash), 4 s cooldown.
2. **Reach** — |tilt| > 18° → the creature's arm moves to that side.
3. **Glow** — eye brightness < 0.22 → eyes glow.
4. **Laugh** — shake magnitude > 14 → speak "It's alive!".
5. **Heartbeat** — every 6 s while any organ is attached → pulse the creature.

Plus a **custom rule** builder (trigger: sound/tilt/dark/shake/button → action:
roar/purr/laugh/flash/vibrate, with a threshold slider), persisted.

**AC.** `A8` At least the five built-ins fire from real telemetry and animate/act; every
firing is logged.

## R9 — "IT'S ALIVE"

A ~6 s orchestration: thunder, all eyes flash, arms rise, every attached voice grows, every
limb pulses, then the creature settles. Runs on a single tab (local fallbacks) and reaches
every limb over the bus.

**AC.** `A9` One click produces the full sequence with no attached limb required.

## R10 — Memory

Room code, reflex toggles, custom rule and the last assembled organ set survive a reload.
Restored organs are shown as **remembered** (stitched, no live limb) and are upgraded to
live when a limb attaches.

**AC.** `A10` Reload restores the creature assembly and reflex toggles.

## R11 — Accessibility, degradation, craft

- Keyboard-operable controls, visible focus, `aria-live` lab log, `aria-pressed` toggles.
- `prefers-reduced-motion` disables decorative animation while keeping state changes.
- Every sound event also produces a text line in the lab log.
- English UI and docs; no trademarks; no emoji; dry laboratory copy.

**AC.** `A11`–`A13` No third-party requests, `node --test tests/` passes, README documents
run/test instructions plus a Kiro section, `.kiro/` holds a real spec + three steering docs
+ a dev-checks hook, `DEVLOG.md` has dated entries.
