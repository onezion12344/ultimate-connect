# ULTIMATE CONNECT — Tasks

Worked in slices, in dependency order. Each slice was checked with `node --check`
and, where it produced behaviour, with a browser test. Acceptance items refer to
the authoritative list in `docs/BRIEF.md` §7.

## Slice 1 — Spec and tooling

- [x] 1.1 `requirements.md`, `design.md`, `tasks.md`
- [x] 1.2 `.kiro/steering/{product,design,protocol}.md`
- [x] 1.3 `.kiro/hooks/dev-checks.json` (syntax on save) and `devlog-on-stop.json`
- [x] 1.4 `tools/dev-check.mjs` — full check, single-file check, DEVLOG append
- [x] 1.5 `package.json` with `test` scripts

## Slice 2 — Shell and creature

- [x] 2.1 `index.html` — brain shell, SVG creature, organ slots, control panels
- [x] 2.2 `styles.css` — palette, two-column grid, panels, limb page, reduced motion
- [x] 2.3 `js/creature.js` — graft/ungraft, jolt, flash, glow, reach, roar, armsUp
- [x] 2.4 `[hidden] { display: none !important }` so the limb page never renders the shell
- [x] 2.5 Breathing is ambient; every other state is a transient class

## Slice 3 — Protocol and transports

- [x] 3.1 `js/protocol.js` — envelope, type registry, `validate()` that never throws
- [x] 3.2 Size limits: 50 MiB files, 16 KiB chunks, 200k text
- [x] 3.3 Room codes excluding `I` and `O`
- [x] 3.4 `js/transport.js` — Bus, BroadcastChannel, Loopback, WebRTC wrapper
- [x] 3.5 Bus dedupes ids, drops self-messages and foreign rooms
- [x] 3.6 `drain()` + `yield()` so a large file paints progress
- [x] 3.7 Demo Limb speaks the real protocol over a loopback pair

## Slice 4 — Hand: clipboard and files

- [x] 4.1 `js/hand.js` `createLedger()` — all transfer state, no DOM
- [x] 4.2 Text both ways with `clipboard:receipt` (`auto` / `manual` / `blocked`)
- [x] 4.3 Blocked clipboard degrades to a visible buffer with COPY, never silent
- [x] 4.4 Inbound text is recorded in the receiver's buffer **and** transfer list
- [x] 4.5 Files: offer → accept → chunk with drain → done → receipt
- [x] 4.6 Receiver verifies byte count; mismatch is reported as failure
- [x] 4.7 Progress on both sides; SAVE link kept after download
- [x] 4.8 `mountUI()` shared by the Brain, the Limb page and the Demo Limb

## Slice 5 — Pairing

- [x] 5.1 `js/rtc.js` — `encodeCode` / `decodeCode`, `compactSdp`
- [x] 5.2 Non-trickle ICE gathering with a 2.5 s cap
- [x] 5.3 Brain: CREATE OFFER CODE, ACCEPT ANSWER, channel → transport
- [x] 5.4 Limb: PAIR WITH THE COMPUTER — offer box, ACCEPT OFFER, answer box, COPY ANSWER
- [x] 5.5 Limb adopts the room from the offer, then re-announces `hello`
- [x] 5.6 Pairing placed **above** the hand panel; fits a 390px phone
- [x] 5.7 `withTimeout` so a failed ICE reports instead of hanging

## Slice 6 — Organs and reflexes

- [x] 6.1 `js/organs.js` — Eye (480px JPEG, brightness), Ear (RMS/peak), Arm, Voice, Pulse
- [x] 6.2 Every organ has a working fallback; denied permission is reported
- [x] 6.3 Synthetic eye frame draws a green iris and trace, not a grey box
- [x] 6.4 Pulse checks `userActivation` before calling `vibrate`
- [x] 6.5 `js/reflexes.js` — `evaluate()` pure, non-mutating, cooldowns, `organCount` gate
- [x] 6.6 Five built-ins: Startle, Reach, Glow, Laugh, Heartbeat
- [x] 6.7 Custom rule builder, persisted
- [x] 6.8 `js/brain.js` — limb registry, reaping, telemetry, reflex firing, log
- [x] 6.9 IT'S ALIVE — 6 s orchestration with local fallbacks
- [x] 6.10 Demo Limb is a modal with backdrop, Escape and click-out to close

## Slice 7 — Tests and docs

- [x] 7.1 `tests/_load.mjs` — loads the real script files into a `vm` sandbox
- [x] 7.2 `tests/protocol.test.mjs`
- [x] 7.3 `tests/reflexes.test.mjs`
- [x] 7.4 `tests/hand.test.mjs` — base64 round trip, chunk arithmetic, size mismatch
- [x] 7.5 `tests/smoke.mjs` — headless Chrome: boot, pair, clipboard, IT'S ALIVE
- [x] 7.6 `tests/pairing.mjs` — two isolated profiles, WebRTC only
- [x] 7.7 `README.md` — run, test, features, Kiro usage, PhoneClip disclosure
- [x] 7.8 `LICENSE` (MIT)
- [x] 7.9 `DEVLOG.md`

## Known limitations (documented, not hidden)

- Same-LAN only for WebRTC: no STUN or TURN, by design.
- QR pairing is out of scope for V1; codes are copy-paste.
- Transferred files are not persisted; receipts last for the session.
- Speech quality depends entirely on the voices the OS provides.
- iOS requires a tap before audio or vibration will fire; the UI says so in the log.
