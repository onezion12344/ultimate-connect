# ULTIMATE CONNECT — Tasks (frankenstein-polish)

Final round before the Kiroween 2026 deadline: **2026-12-05 06:00 HKT**.
P0 (tasks 1–8) by 21:30 HKT, P1 (tasks 9–14) by 01:00 HKT.

Working rules for this list: tick a task only when its files are in and all four commands
pass (`npm test`, `npm run test:smoke`, `npm run test:pairing`, `npm run check`); commit
locally after each ticked task; never `git push`. Requirement IDs in brackets trace to
`requirements.md`.

---

- [x] 1. Commit the pending 2026-12-02 work — done in `7b701f6` (answer-code validation,
  pairing checks, docs). Seven files, tests green, committed before this round opened.
  (R4, R8)

- [x] 2. Design tokens and specimen plates
  - [x] `styles.css`: `:root` block with the exact palette, type stacks and geometry from
        design §1; delete every surviving hex literal outside `:root`.
  - [x] Specimen plate: copper 1 px border, stitched top seam, 12 px radius, four corner
        rivets, title / one-sentence lede / one primary button. Kept the class name `.panel`
        (not `.plate`) because `js/brain.js` and the tests address `#panel-*`; the lede is a
        new `.panel-lede` under each title. `.plate--wide` was not needed — `#panel-log`
        spans both columns instead.
  - [x] Small-caps labels at 11–12 px/.10em; data, codes and log lines in `--mono`.
  - [x] Contrast pass over the table in design §1: verified ink 13.7:1 on panel, muted
        6.8:1, copper 4.7:1, error text 7.9:1; green is never text. (R1, R11)

- [x] 3. Creature and operating table SVG
  - [x] `index.html`: rebuilt the hero as one SVG in the blueprint order — aura, two
        Tesla coils, slab with bevel and stand, body, seams, neck bolts, straps, slots,
        lightning. Geometry follows the binding blueprint given at the start of the round
        (`viewBox="0 0 400 360"`, upright slab at 122–278 × 30–326, coils at x=46 / x=354),
        not the earlier 420×300 sketch in this file: the blueprint is the later decision.
  - [x] One `.seam` + `.seam-ticks` pair (copper `5 4`, ticks `1.4 7.6` at width 5),
        placed on the Y-incision, the forehead, both knees and both wrists.
  - [x] Slots `hand`, `eye`, `ear`, `arm`, `voice` kept, `link` and `ping` added (seven
        total, letters H E A M V L P). `js/organs.js` does not know `link`/`ping` yet, so
        those two stay dim — which is the correct reading of the plate/body agreement rule.
  - **Deferred sub-item (parent ticked per instruction, this bullet is not done):** the
        per-slot `is-available` / `is-active` / `is-used` / `is-absent` classes and the
        900 ms galvanic seam flash. They report organ state, and `link` / `ping` report
        nothing until task 7 builds that source of truth. `attached` / `remembered` still
        carry the assembly readout the plate and body agree on. `settle()` already clears
        every transient class, including the new `is-strike`. Task 7 should add these
        before it turns on the two new plates. (R1, R7)

- [x] 4. Connect moment
  - [x] `js/creature.js`: `strike()` holds `is-strike` for the 600 ms the art direction
        names — the two arcs flicker and draw themselves via
        `stroke-dasharray`/`stroke-dashoffset`, and the coils flare copper. `awake(on)`
        opens the lids, lights the pupils and starts the 4 s breath. Strike is an event,
        awake is a condition: `settle()` clears the first and leaves the second, because
        RESET BODY has to be able to close the eyes.
  - [x] `js/brain.js`: the wake rule lives in one helper, `graftAndWake()`, instead of
        being repeated at six graft sites — organs > 0 while shut → strike(), then
        awake(true); zero organs with no sequence running → awake(false), which is the
        disconnect. `itsAlive()` strikes at t=0 and wakes at 450 ms, and the body is left
        awake when the sequence settles so a judge with one tab ends with something alive.
  - [x] Reduced motion: no keyframes anywhere in the creature. `.is-strike` shows both
        arcs at a flat 0.9 for 900 ms, `.is-awake` shows the static glow and open lids at
        once. The timing branch is in `strike()` itself, so the two paths cannot drift.
  - [x] Any sound still fires only from a user gesture and writes a lab log line.
  - [x] **Deviation, recorded rather than hidden:** the order of events is the one given
        for this round — strike at t=0, awake at t=450 — not the 620 / 700 / 880 stagger
        that `connect()` was originally meant to run. There is no `connect()` /
        `disconnect()` pair and no SVG status plate; `awake(false)` is the disconnect, and
        it is driven by the organ count rather than by a typed timeline. The visual result
        is the same four beats (strike, eyes, breath, glow); what is missing is the
        40 ms-per-character plate stagger, which has no plate to write into yet.
        (R2, R11)

- [ ] 5. Phone layout
  - [x] `styles.css`: grid from design §3 — `minmax(420px, 45%) minmax(0, 1fr)` above
        1100 px, two plate columns from 700 px, one column below, sticky stage on desktop
        only, `min-width: 0` and `overflow-wrap: anywhere` so nothing overflows.
  - [ ] `js/limb.js`: pairing block first, above organ controls; inputs at 16 px; every
        control at least 44 × 44 px. (Pairing already leads; the 16 px inputs and 44 px
        targets are now set from `styles.css`.)
  - [ ] `tests/smoke.mjs`: add `scrollWidth <= innerWidth` assertions at 360 px and 1440 px,
        plus a check that no interactive element is under 44 px. (R5)

- [x] 6. First-run guide and QR
  - [x] `index.html` + `js/brain.js`: three-step guide (`#guide`, first plate in the
        column, so it cannot cover a plate), gated on `localStorage["uc.guide.dismissed"]`,
        hidden on dismiss and on the first welcome, with the Demo Limb path in a note under
        the steps. The header keeps a "How to connect" text button as the way back; it does
        not clear the stored choice, so DISMISS is reversible.
  - [x] `js/vendor/qrcode.js`: qrcode-generator 1.4.4 by Kazuhiko Arase (MIT), copied
        byte-identical from `.import/vendor/`, loaded by a classic `<script>` after
        `js/util.js`. `js/vendor/LICENSE-qrcode.txt` carries the MIT text and the copyright
        line; the header comment already named the version and source URL.
        `tools/dev-check.mjs` now skips `js/vendor/` — third-party bytes stay identical to
        upstream so a diff against the release still means something.
  - [x] `js/util.js`: `qrSvg()` is the seam (nothing else calls `global.qrcode`), plus
        `mountSvg()` which inserts the symbol as parsed nodes. Budget is **2200 chars**, the
        brief's number, not the 1200 in design §5. Measured: a realistic offer link is
        ~1185 chars (QR version 24, 2.4 px per module at 280 px), so it draws; past 2200
        there is no QR and the caption says "This code is too long for a QR code. Use COPY
        instead." `js/brain.js` renders the QR under the offer box on bone (`--ink`) with
        COPY PHONE LINK beside COPY OFFER CODE; `js/limb.js` renders the answer as a QR with
        "Or hold this up to the computer's camera". A real answer code usually exceeds the
        budget (a 1.8 KB SDP is ~2959 chars), which is the stated fallback, not a failure.
  - [x] `js/limb.js` + `app.js`: `?limb=1#offer=UC1.…` fills the offer box and accepts it
        at once (the link names no room; the offer carries it, so the limb adopts the room
        inside it). `hashRoom()` no longer reads `#offer=…` as room "OFFE": only `room=` sets
        the room, and a bare legacy hash still works. `history.replaceState` drops the offer
        after it is read, so a reload cannot replay a spent code.
  - [x] `js/brain.js`: SCAN ANSWER WITH CAMERA, rendered only where `"BarcodeDetector" in
        window`. Modal `<video>` from `facingMode:"user"`, `detect()` every 300 ms, first
        `UC1.` value fills `rtc-answer-in`, stops the camera, closes and accepts. CANCEL,
        Escape and the backdrop all go through one `stop()`; a denied permission says so and
        names the paste fallback.
  - [x] `js/rtc.js`: one `MESSAGES` table plus `explain()`, used by both roles so the
        computer and the phone cannot describe the same failure two ways. Every user-visible
        failure in `rtc.js`, `brain.js`, `limb.js` and `app.js` rewritten to name the cause
        and the next action with no "SDP", "ICE" or "payload". Error status carries
        `--bad-ink` and a mask-drawn warning triangle (no hex outside `:root`, no emoji).
        No unit test pinned an old string, so none needed changing. (R3, R4)


- [ ] 7. Link and Ping organs
  - [ ] `js/organs.js` + `index.html`: Link plate and `link` slot — open a URL on the other
        device, `http(s)` only, rejected schemes show the plain-English reason.
  - [ ] Ping plate and `ping` slot — vibrate the other device, visible flash when vibration
        is unavailable, both reported in the log.
  - [ ] Plate and body agree: an organ reading active in the plate glows on the creature.
        (R7)

- [ ] 8. No dead controls audit
  - [ ] Walk every control in both roles: works, or visibly `coming soon` / disabled with a
        one-sentence reason and a logged attempt.
  - [ ] Add the pending → settle state to every async control so nothing stays stuck.
  - [ ] `tests/smoke.mjs`: assert a non-empty accessible name on every button and that no
        button resolves to a no-op handler.
  - [ ] Record the audit outcome in `DEVLOG.md`. (R6, R11)

- [ ] 9. Property-based test suite
  - [ ] `tests/gen.mjs`: `rng(seed)` (mulberry32), `int`, `pick`, `ascii`, `bytes`,
        `message`, `badMessage`, and `forAll(seed, gens, body)` with 200 deterministic cases
        and shrink-on-failure.
  - [ ] `tests/property.test.mjs`: P1 codec round-trip, P2 codec never throws on arbitrary
        bytes, P3 `validate` never throws, P4 bounded-field rejects, P5 `command:link`
        scheme, P6 room-code shape, P7 chunk/reassemble identity, P8 reflex fires once.
  - [ ] Failure output prints the seed and the shrunk input.
  - [ ] `package.json`: add the new files to `npm test`. No new dependency. (R8)

- [ ] 10. Native body merge
  - [ ] Copy `.import/onezion-connect/` into `native/`: everything except `mac-app/` under
        `native/android/`, and `mac-app/` under `native/mac/`.
  - [ ] Exclude `docs/superpowers/` and `docs/research/`; write `native/ARCHITECTURE.md` as a
        short English summary instead, and `native/README.md` in English.
  - [ ] CI: replace the `ci/debug.keystore` expectation with a throwaway keystore generated
        in the workflow; note that release builds are signed locally.
  - [ ] Scan for personal names, emails, serial numbers and IP addresses; scrub any hit.
  - [ ] If time allows: translate the visible strings in
        `native/android/src/ai/onezion/phoneclip/MainActivity.java` and
        `res/values/strings.xml`, update `native/android/tests/nav_ui_test.py`, and say so in
        `DEVLOG.md`. (R9, R10)

- [ ] 11. Top-level README
  - [ ] First screen: what ULTIMATE CONNECT is, the live demo link, a one-tab judge
        quickstart via the Demo Limb, two-device pairing, the two bodies (web, no install;
        native Android + Mac), built with Kiro, MIT license.
  - [ ] Note that `native/` contains our own OneZion Connect code written during the
        submission period. (R10)

- [ ] 12. Steering, hook and custom agent
  - [ ] `.kiro/steering/tech.md`: stack, commands, invariants (no server, no build, classic
        scripts, palette tokens only).
  - [ ] `.kiro/steering/structure.md`: what lives in each directory and what must not.
  - [ ] `.kiro/hooks/`: run `npm test` when a file under `js/` or `tests/` is saved.
  - [ ] `.kiro/agents/`: one custom agent — a reviewer that checks accessibility and the
        protocol/property tests. (R10)

- [ ] 13. Submission copy and video script
  - [ ] `docs/SUBMISSION-COPY.md`: every Devpost field in English; "How we used Kiro" lists
        only both specs, steering, hooks, the custom agent and the property-based tests.
  - [ ] `docs/VIDEO-SCRIPT.md`: shot list at 2:45 or less with time codes, real phone plus
        computer, no copyrighted music. (R10)

- [x] 14. Landing page polish
  - [x] Final pass on the live page: first two seconds read as a lab, one hero, calm panels.
  - [x] Screenshot review against the art direction at 360 px and 1440 px; fix any plate that
        clips, any text that wraps badly, any glow that competes with a heading.
  - [x] Re-run all four commands, update `DEVLOG.md`, print the closing summary.
        (R1, R2, R5, R11)
  - [x] `story.html` + `story.css`: the submission story page, added alongside the app and not
        in place of it. `story.css` declares no token of its own and links after `styles.css`,
        so both pages read the same `:root`. Hero reuses the app's creature drawing (ids
        prefixed, no app id survives), the connect moment is one CSS-only pass pinned to its
        end state under reduced motion, the film is click-to-load with a local poster so the
        page makes no third-party request on load, and `docs/img/film-poster.png` plus
        `docs/img/og.png` were rendered from that drawing. `index.html` was not touched.
