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

- [ ] 3. Creature and operating table SVG
  - [ ] `index.html`: rebuild the hero as one `viewBox="0 0 420 300"` SVG with layers in
        design §2 order — vignette, two flickering lamp glows, tesla coils, `#bolt`,
        table slab and trestles, body, seams, neck bolts, slots, eyes.
  - [ ] `#seam` path definition plus six placements (shoulder L/R, wrist L/R, hip L/R),
        copper dashed with cross ticks at 6 joins.
  - [ ] Keep `data-slot` names `hand`, `eye`, `ear`, `arm`, `voice`; **add** `link` (nerve
        bundle down the spine) and `ping` (electrode stub on the chest). Reflexes is the
        intrinsic heart at `.organ-heart`, not a slot.
  - [ ] `js/creature.js`: per-slot state classes `is-available`, `is-active`, `is-used`,
        `is-absent`; seam flashes galvanic for 900 ms when its organ fires; `settle()`
        clears all. (R1, R7)

- [ ] 4. Connect moment
  - [ ] `js/creature.js`: `connect()` running the design §4 timeline — strike at t=0 with
        the `#bolt` dashoffset draw over 600 ms, coils flare, one 90 ms 6 % green flash;
        eyes open at t≈620; breathing starts at t≈700 on a 4 s cycle; status plate reaches
        `IT'S ALIVE` at t≈880. Total settle 4.6 s. Idempotent while connected.
  - [ ] `disconnect()` reverses in 400 ms: breathing stops, eyes close, plate back to
        `AWAITING CURRENT`.
  - [ ] Reduced-motion branch inside `connect()`: single static glow, eyes already open,
        plate set immediately, no bolt, no flash, no stagger.
  - [ ] Any sound fires only from a user gesture and always writes a lab log line.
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
