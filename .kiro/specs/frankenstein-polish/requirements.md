# ULTIMATE CONNECT — Requirements (frankenstein-polish)

**Round.** The last round before the Kiroween 2026 deadline, **2026-12-05 06:00 HKT**
(Dec 4, 2:00 pm PT). P0 items are due 21:30 HKT, everything else by 01:00 HKT.

**What this round changes.** Not the protocol, not the product envelope. This round makes
the page *releasable* and makes it read as Dr. Frankenstein's laboratory: an operating
table, a creature stitched from organs, copper seams, galvanic green lightning, a dim lab
with flickering lamps. The bridge stays the product; the creature stays the interface.

**Authority.** `.kiro-task.md` at the repo root is the owner's brief. Its "Art direction"
section is **binding**: it fixes the palette, the type stack, the hero composition, the
connect moment, the plate styling and the two-breakpoint layout. Where a requirement below
and the art direction disagree, the art direction wins and this file is amended in the same
commit.

**Prior art.** The V1 spec in `.kiro/specs/ultimate-connect/` still holds for role selection,
the message bus, transports, pairing codes and the file-transfer sequence. This round does
not re-open those. It re-skins them and closes the gaps a judge would hit in the first
ninety seconds.

**Vocabulary.**
- **Brain** — the computer tab. **Limb** — the phone or tablet tab.
- **Organ** — one capability (Hand, Eye, Voice, Link, Ping, Reflexes, Demo Limb).
- **Plate** — one specimen plate panel holding one organ's title, one sentence, one action.
- **Slot** — a graft point on the creature body, addressed by `data-slot`.
- **Alive state** — galvanic green is reserved for it: connected glow, lightning, active organ.

**Non-negotiables carried over from V1 (restated because this round touches the UI).**
No server. No accounts. No third-party request at runtime. No web fonts from a CDN. Every
denied permission is reported in the UI and the lab log. A transfer is complete only when
the receiver confirms it. The Demo Limb speaks the real bus over the loopback transport.

---

## R1 — The lab look

**User story.** As a judge, I want the page to look like a Victorian laboratory at night —
restrained, one hero, calm panels — so that the Frankenstein idea is legible in the first
two seconds without reading a word.

**Acceptance criteria.**

- WHEN the Brain page loads THEN THE SYSTEM SHALL paint the ground with lab dark `#0b0f0c`
  and panels with `#141a15`, exposed as CSS custom properties rather than literals.
- WHEN any text is rendered THEN THE SYSTEM SHALL use bone `#e8e2d0` for body text, muted
  `#9aa39a` for secondary text, and oxidised copper `#b87333` for frames, bolts and borders.
- WHEN a state means *alive, succeeded, or focus* THEN THE SYSTEM SHALL use galvanic green
  `#7cff6b` and SHALL NOT use it for decoration, headings, or body text.
- WHEN a state means *error* THEN THE SYSTEM SHALL use rust `#a8433a` for borders and marks,
  and SHALL render the error text itself in a colour that meets R11.
- WHEN a heading is rendered THEN THE SYSTEM SHALL use the system serif stack
  `"Iowan Old Style", "Palatino Linotype", Georgia, serif` with letter-spaced small caps for
  labels, and SHALL set codes and identifiers in `ui-monospace`.
- WHEN the page loads THEN THE SYSTEM SHALL issue zero requests to a third-party origin, and
  SHALL load no web font file.
- WHEN the hero renders THEN THE SYSTEM SHALL show one SVG creature lying on an operating
  table, composed of **separate organ parts**: hand, eye, mouth/voice, ear, heart (reflexes),
  nerve (link), and limb (demo).
- WHEN the creature is drawn THEN THE SYSTEM SHALL place copper bolts on the neck and run
  copper stitch seams along the joins, drawn as a dashed path with small cross ticks.
- WHEN an organ's capability is unavailable THEN THE SYSTEM SHALL render its part dim; WHEN
  it is active or just used THEN THE SYSTEM SHALL render it glowing in galvanic green.
- WHEN the ambient scene runs THEN THE SYSTEM SHALL render dim lab lighting with slowly
  flickering lamps, using no more than one flickering region on screen at a time so the page
  never becomes an attention machine.
- WHEN a panel is rendered THEN THE SYSTEM SHALL style it as a brass-framed specimen plate:
  1 px copper border, stitched top seam, 12 px radius, one title, one plain sentence, and one
  primary button.
- WHEN the layout is inspected THEN THE SYSTEM SHALL contain no comic font, no dripping-blood
  effect, no jump scare, no copyrighted art, and no emoji used as an icon.

## R2 — The connect moment

**User story.** As a judge, I want connecting two devices to visibly bring the creature to
life, so that "one body" is something I see rather than something I am told.

**Acceptance criteria.**

- WHEN the first limb completes `hello`/`welcome` THEN THE SYSTEM SHALL play the connect
  moment exactly once per successful connection.
- WHEN the connect moment begins THEN THE SYSTEM SHALL arc a green SVG lightning bolt from
  the two Tesla coils at the sides onto the creature, lasting approximately 600 ms.
- WHEN the lightning ends THEN THE SYSTEM SHALL open the creature's eyes, start a slow chest
  breath on a 4 s cycle, and change the status plate to read `IT'S ALIVE`.
- WHILE the creature is connected THEN THE SYSTEM SHALL keep breathing as ambient motion and
  SHALL keep the eyes open.
- WHEN the connection drops THEN THE SYSTEM SHALL close the eyes, stop breathing, and restore
  the status plate to its unconnected text.
- WHILE `prefers-reduced-motion: reduce` is set THEN THE SYSTEM SHALL replace the lightning,
  the eye opening and the breathing with a single static green glow, and SHALL NOT animate.
- WHEN any sound plays during the moment THEN THE SYSTEM SHALL trigger it only from a user
  gesture, and SHALL also write a line to the lab log so nothing is communicated by audio
  alone.

## R3 — First-run guide

**User story.** As a judge opening the link cold, I want three plain steps telling me what to
do, so that I can reach a working demo without reading documentation.

**Acceptance criteria.**

- WHEN the Brain page is opened for the first time in this browser THEN THE SYSTEM SHALL show
  a guide of exactly three numbered steps: (1) open this page on your computer, (2) open it on
  your phone, (3) connect.
- WHEN the guide is shown THEN THE SYSTEM SHALL place it above or beside the organ plates,
  without covering any plate or the connect control.
- WHEN the guide is dismissed or the first connection succeeds THEN THE SYSTEM SHALL hide the
  guide and SHALL remember that choice in `localStorage`.
- WHEN the guide is on screen THEN THE SYSTEM SHALL offer a one-tab path for a judge with a
  single device, labelled as the Demo Limb.
- WHEN the guide's text is read on a 360 px viewport THEN THE SYSTEM SHALL present it without
  horizontal scrolling and without truncation.

## R4 — Pairing you can finish

**User story.** As a phone user, I want to pair with the computer in one obvious step and
understand any failure in plain English, so that a bad code or a blocked camera does not end
the demo.

**Acceptance criteria.**

- WHEN a pairing code exists and its encoded URL is short enough to encode as a QR code THEN
  THE SYSTEM SHALL display a scannable QR code for the phone link.
- IF the encoded URL exceeds the QR capacity limit THEN THE SYSTEM SHALL omit the QR code and
  SHALL present copy-paste pairing instead, with the reason stated in one sentence.
- WHEN a code is shown for copying THEN THE SYSTEM SHALL provide a Copy button with a touch
  target of at least 44 px, and SHALL confirm the copy in the UI and in the lab log.
- WHEN a pairing attempt fails THEN THE SYSTEM SHALL state what happened and what to do next
  in plain English, naming the likely cause (wrong code, expired code, camera permission
  denied, not on the same network) and the next action.
- IF clipboard write is refused by the browser THEN THE SYSTEM SHALL select the code text and
  tell the user to copy it manually.
- WHEN a limb connects THEN THE SYSTEM SHALL show the limb in the body's limb list with its
  role and connected state.
- WHEN the pairing screen is shown THEN THE SYSTEM SHALL NOT require an account, an email, or
  any server call.

## R5 — Touch targets and layout

**User story.** As a phone user, I want every control big enough to hit and every layout to fit
my screen, so that the demo does not fail on the judge's own phone.

**Acceptance criteria.**

- WHEN any interactive control is rendered on either role THEN THE SYSTEM SHALL give it a hit
  area of at least 44 × 44 px.
- WHEN the Brain page is rendered at 360 px width THEN THE SYSTEM SHALL show the creature as a
  compact header and stack the organ plates in a single column.
- WHEN the Brain page is rendered at 1440 px width THEN THE SYSTEM SHALL place the creature on
  the left at approximately 45 % of the content width and the organ plates in a two-column grid
  on the right.
- WHEN either breakpoint is measured THEN THE SYSTEM SHALL keep
  `document.scrollWidth <= window.innerWidth`; no horizontal overflow is permitted.
- WHEN the viewport is between the two breakpoints THEN THE SYSTEM SHALL interpolate without
  clipped plates or overlapping text.
- WHEN a text input receives focus on a phone THEN THE SYSTEM SHALL use a font size of at least
  16 px so iOS does not zoom the page.
- WHEN the user's text scale is increased THEN THE SYSTEM SHALL reflow rather than clip.

## R6 — No dead controls

**User story.** As a judge, I want every button to do something or say it is not ready, so that
I never press a control and conclude the project is broken.

**Acceptance criteria.**

- WHEN a control is present in the UI THEN THE SYSTEM SHALL either perform its action or be
  visibly marked `coming soon`, disabled with an explanation, and SHALL log the attempt.
- WHEN a control's capability is unavailable on this device THEN THE SYSTEM SHALL disable that
  control, state the missing capability in one sentence, and name the fallback if one exists.
- WHEN a control performs an async action THEN THE SYSTEM SHALL show a pending state and SHALL
  re-enable the control when the action settles, successfully or not.
- WHEN the whole UI is audited THEN THE SYSTEM SHALL contain zero `<button>` elements and zero
  click handlers that resolve to no operation.
- WHEN the audit is run at the end of the round THEN THE SYSTEM SHALL record the result in
  `DEVLOG.md`.

## R7 — Organs

**User story.** As a judge, I want each organ to do exactly what its label says on both
devices, so that the concept holds when I test it rather than only when I read it.

**Acceptance criteria.**

- WHEN the Hand organ is used THEN THE SYSTEM SHALL move clipboard text and files in both
  directions, SHALL show progress during a file transfer, and SHALL show a receipt on
  completion.
- IF the received size differs from the offered size THEN THE SYSTEM SHALL report a size
  mismatch as a failure in both UIs, and SHALL NOT report success.
- WHEN the Eye organ is used THEN THE SYSTEM SHALL stream the phone camera to the computer as
  telemetry frames, and SHALL capture a snapshot on demand.
- WHEN the Voice organ is used THEN THE SYSTEM SHALL speak the supplied line on the other
  device, and SHALL report when speech synthesis is unavailable there.
- WHEN the Link organ is used THEN THE SYSTEM SHALL open the URL on the other device, and
  SHALL accept only `http(s)` URLs.
- WHEN the Ping organ is used THEN THE SYSTEM SHALL vibrate or flash the other device, and
  SHALL use a visible flash when vibration is unavailable.
- WHEN the Reflexes organ is armed THEN THE SYSTEM SHALL evaluate the rule set against incoming
  events and fire the configured action once per rule per trigger.
- WHEN the Demo Limb is used THEN THE SYSTEM SHALL exercise every organ in one tab over the
  loopback transport, using the real message bus and real validation.
- WHEN an organ's panel is read THEN THE SYSTEM SHALL show its graft state on the creature and
  its state in the plate consistently: an organ that reads "active" in the plate SHALL glow on
  the body.

## R8 — Property-based tests

**User story.** As a maintainer, I want the codec and the message protocol tested against
generated inputs, so that a malformed or unusual input cannot break a listener in front of a
judge.

**Acceptance criteria.**

- WHEN `npm test` runs THEN THE SYSTEM SHALL execute property-based tests for the pairing codec
  and the message protocol, and SHALL fail the run if any property fails.
- WHEN a property fails THEN THE SYSTEM SHALL report the seed and the shrunk input so the
  failure is reproducible.
- WHEN arbitrary bytes are decoded by the pairing codec THEN THE SYSTEM SHALL return a result
  object and SHALL NOT throw.
- WHEN a valid message is encoded and decoded THEN THE SYSTEM SHALL recover a message equal to
  the original in every field the protocol defines.
- WHEN an arbitrary object is passed to `protocol.validate` THEN THE SYSTEM SHALL return
  `{ok:false, reason}` or `{ok:true, msg}` and SHALL NOT throw.
- WHEN a message violates a bounded field THEN THE SYSTEM SHALL reject it: bad `v`, bad `room`
  shape, over-long `from`, out-of-range `unit`, oversized `filesize`, oversized `base64`, and a
  `command:link` with a non-`http(s)` scheme.
- WHEN the generator is run twice with the same seed THEN THE SYSTEM SHALL produce the same
  sequence of inputs.
- WHEN the suite is inspected THEN THE SYSTEM SHALL add no new runtime or test dependency.

## R9 — The native body

**User story.** As a judge, I want to see that this creature already has a native body, so that
the entry reads as a product line rather than a weekend sketch.

**Acceptance criteria.**

- WHEN the repository is inspected THEN THE SYSTEM SHALL contain the native project under
  `native/`, with `native/android/` holding everything except `mac-app/` and `native/mac/`
  holding the macOS menu-bar app.
- WHEN `native/` is inspected THEN THE SYSTEM SHALL NOT contain `docs/superpowers/` or
  `docs/research/`, and SHALL carry a written English summary of the native architecture in
  `native/ARCHITECTURE.md`.
- WHEN `native/README.md` is read THEN THE SYSTEM SHALL describe the app in English.
- WHEN the Android CI workflow runs THEN THE SYSTEM SHALL generate a throwaway debug keystore
  in CI rather than expect a published `ci/debug.keystore`, and SHALL state that release builds
  are signed locally.
- WHEN the native sources are scanned THEN THE SYSTEM SHALL contain no personal name, email,
  serial number or IP address.
- IF visible Android strings are translated to English THEN THE SYSTEM SHALL update
  `native/android/tests/nav_ui_test.py` to match, and SHALL record the translation in
  `DEVLOG.md`.

## R10 — English, everywhere a person reads

**User story.** As a judge, I want the README and the submission to be in English, so that I can
evaluate the entry without translating it.

**Acceptance criteria.**

- WHEN the README's first screen is read THEN THE SYSTEM SHALL cover what ULTIMATE CONNECT is,
  the live demo link, a one-tab judge quickstart via the Demo Limb, how to pair two devices, the
  two bodies of one creature (web, no install; native Android + Mac), that it is built with
  Kiro, and the license.
- WHEN `docs/SUBMISSION-COPY.md` is read THEN THE SYSTEM SHALL contain every Devpost field in
  English, and its "How we used Kiro" section SHALL list only what the repo shows: both specs,
  steering, hooks, the custom agent, and the property-based tests.
- WHEN the native-code disclosure is read THEN THE SYSTEM SHALL state plainly that `native/`
  contains the team's own OneZion Connect code, written during the submission period.
- WHEN `docs/VIDEO-SCRIPT.md` is read THEN THE SYSTEM SHALL contain a shot list of 2:45 or less
  with time codes, filmed on a real phone plus a computer, with no copyrighted music.
- WHEN the UI is scanned THEN THE SYSTEM SHALL contain no user-facing Chinese string.

## R11 — Contrast and accessible names

**User story.** As a judge using a bright room or a screen reader, I want to read and operate
everything, so that the lab mood never costs legibility.

**Acceptance criteria.**

- WHEN any text is rendered THEN THE SYSTEM SHALL meet WCAG 2.1 AA: at least 4.5:1 for body
  text and at least 3:1 for text at 24 px or larger.
- WHEN galvanic green is used THEN THE SYSTEM SHALL NOT carry body text in it.
- WHEN a state is conveyed by colour alone THEN THE SYSTEM SHALL also convey it by text, shape,
  or position.
- WHEN an interactive control is rendered THEN THE SYSTEM SHALL expose an accessible name, and
  SHALL keep a visible `:focus-visible` indicator in copper or green.
- WHEN a toggle is rendered THEN THE SYSTEM SHALL expose `aria-pressed`; WHEN a modal is open
  THEN THE SYSTEM SHALL set `aria-modal` and move focus into it; WHEN a status changes THEN THE
  SYSTEM SHALL announce it through an `aria-live` or `role="status"` region.
- WHEN the operating table SVG is read by assistive technology THEN THE SYSTEM SHALL expose a
  name and a short description, and SHALL mark purely decorative glyphs as hidden.
- WHILE `prefers-reduced-motion: reduce` is set THEN THE SYSTEM SHALL keep every state change
  and remove every animation.
- WHEN the page is operated by keyboard only THEN THE SYSTEM SHALL reach and activate every
  control in a visible order.
