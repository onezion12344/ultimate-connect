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

- [ ] 6. First-run guide and QR
  - [ ] `index.html` + `js/brain.js`: three-step guide (open on computer → open on phone →
        connect), gated on `localStorage["uc.guideSeen"]`, hidden on dismiss or first
        welcome, with a one-tab Demo Limb path in step 3. Never covers a plate.
  - [ ] `js/vendor/qrcode.min.js`: vendor a small MIT encoder, matrix output only, no DOM,
        no network; license header intact. `js/vendor/README.md`: name, version, license,
        purpose.
  - [ ] `js/brain.js`: QR gate — render only when the encoded URL is ≤ 1200 characters;
        otherwise print "The pairing link is too long for a QR code — copy it below."
  - [ ] `js/util.js`: `copyToClipboard()` with clipboard API → textarea fallback → select
        and advise; 44 px Copy buttons with a 1.6 s `Copied` state and a log line.
  - [ ] `js/brain.js`: `MESSAGES` table for `bad_room`, `room_expired`, `not_same_net`,
        `no_camera`, `no_clipboard`, `no_speech`, `offer_stale`; every message names the
        cause and the next action. (R3, R4)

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

- [ ] 14. Landing page polish
  - [ ] Final pass on the live page: first two seconds read as a lab, one hero, calm panels.
  - [ ] Screenshot review against the art direction at 360 px and 1440 px; fix any plate that
        clips, any text that wraps badly, any glow that competes with a heading.
  - [ ] Re-run all four commands, update `DEVLOG.md`, print the closing summary.
        (R1, R2, R5, R11)
