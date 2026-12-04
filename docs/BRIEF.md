# OneZion Connect — build brief (v1)

You are the lead engineer on a Kiroween 2026 entry in the **Frankenstein** category:
*"Stitch together a chimera of technologies into one app. Bring together seemingly
incompatible elements to build something unexpectedly powerful."*

The owner's concept is **ZionConnect**: one main app (the shell) plus satellite apps,
joined by a **ShortCuts protocol**. We are adapting that idea into a serverless web app
called **OneZion Connect**: a lab where spare browser tabs, phones and tablets are
grafted onto one creature as **organs** — eye, ear, arm, voice, pulse — and a **reflex
engine** makes them act as one body.

Read this whole file before writing code. Work only inside `ultimate-connect/`.
Do not modify anything at the repository root (the Magpie/Kiro bridge lives there).

---

## 1. The one-line pitch

**OneZion Connect — stitch your phone and computer into one body, from a web page.**

This is the **ZionConnect / PhoneClip** idea reborn for the browser: phone and computer
join as one creature, and the lab is the interface. One side is the **Brain** (usually
the computer), the other is the **Limb** (usually the phone). Once grafted, the two can:

- **Hand** — send clipboard text and files both ways (the PhoneClip core).
- **Eye** — use the phone camera as the computer's camera, with snapshots.
- **Voice** — speak a line on the other device / play a tone.
- **Ear** — stream the phone microphone level (and audio, if time) to the computer.
- **Link** — open a URL on the other device.
- **Ping** — vibrate / flash the other device to find it.
- **Arm** — move the creature with the phone's motion (the lab toy layer).

No install, no account, no server: a static web page. Pairing is peer-to-peer over
WebRTC (manual QR / copy-paste handshake), with same-browser tabs using
BroadcastChannel for an instant demo. The Frankenstein creature is how the connection
is shown; the transfers are the product.

Why it matters: PhoneClip proved people want a phone↔computer clipboard and file
bridge, but it needs an Android app and a Mac app. OneZion Connect's web body does the
same job between **any** two devices with a browser — iPhone to Windows, Android to Mac —
and adds camera, links and pings. The creature makes an invisible data channel visible.

> Keep the original lab/creature direction below, but the product layer is now the
> bridge above. The "organs" include **Hand (clipboard + files)** and **Link (URLs)**
> as first-class organs, in addition to Eye/Ear/Voice/Pulse/Arm.

## 2. Non-negotiable constraints

- **Static, zero-dependency, zero-build.** Plain HTML/CSS/JS. No npm, no bundler, no
  framework, no CDN, no external fonts, images or audio. Everything must work offline
  (and ideally from `file://`, so use classic `<script>` tags, not ES modules).
- **English UI and docs** (the hackathon requires English submission materials).
- **No third-party trademarks, no copyrighted music.** All sounds are synthesised with
  Web Audio; all art is CSS/SVG/Canvas drawn in the repo.
- **The repo root of the final submission must contain `.kiro/`** — create it here in
  `ultimate-connect/.kiro/` and actually use it (spec + steering + hooks).
- **Chrome/Safari/Edge on desktop and Android/iOS.** Graceful degradation when a
  permission or API is unavailable; never a dead button.
- **Accessibility:** keyboard-operable controls, visible focus, reduced-motion support,
  text alternatives for sound events.
- **Timebox:** a playable skeleton within the first working session; V1 complete before
  the owner's review. Prefer a smaller polished app over a larger broken one.

## 3. Architecture

```
ultimate-connect/
  index.html                 # one page, two roles: Brain (default) and Limb (?limb)
  styles.css                 # lab aesthetic, responsive, reduced-motion
  app.js                     # boot + UI wiring
  js/
    protocol.js              # message schema, ids, validation
    transport.js             # BroadcastChannel transport (and a WebRTC hook if time)
    organs.js                # capability detection + telemetry producers
    reflexes.js              # pure trigger -> action engine (unit-tested)
    creature.js              # SVG creature + animation state
    audio.js                 # Web Audio synth (hum, thunder, growl, heartbeat)
    storage.js               # localStorage/IndexedDB persistence
  tests/reflexes.test.mjs    # node --test, pure logic only
  .kiro/specs/ultimate-connect/{requirements,design,tasks}.md
  .kiro/steering/{product,design,protocol}.md
  .kiro/hooks/dev-checks.json
  README.md  LICENSE  DEVLOG.md
```

- **Roles.** `index.html` is the Brain. `index.html?limb=1#room=CODE` is a Limb.
  The Brain creates a 4-letter room code and stores it in the URL hash.
- **Transport.** Same-browser tabs use `BroadcastChannel("ultimate-connect:"+room)`.
  Design the protocol transport-agnostic so a WebRTC data channel can be added later;
  only implement WebRTC if the rest is done and tested.
- **Message envelope.** `{v:1, room, from, to, type, ts, payload}`. Types:
  `hello`, `welcome`, `organ:attach`, `organ:detach`, `telemetry:*`, `command:*`,
  `reflex:fire`, `bye`. Validate every inbound message; ignore malformed ones.
- **Limb lifecycle.** Limb sends `hello` with its capabilities; Brain replies
  `welcome` with a limb id and the organ it should run; Limb starts producing
  telemetry; closing the tab sends `bye` (and the Brain also times out silent limbs).
- **Brain state.** Attached limbs, their organs, latest telemetry, enabled reflexes,
  event log. The creature's parts light up per attached organ.

## 4. Organs (each must be real, with a fallback)

| Organ | Limb capability | Telemetry / command | Fallback |
|---|---|---|---|
| **Hand** | clipboard write + file receive; file picker/drag-drop; `navigator.clipboard.writeText` on a user gesture | `command:clipboard {text}`, `file:offer {name,size,mime}`, `file:chunk`, `file:done`, `command:link {url}` | a visible "Copy" button + download link when clipboard is blocked |
| **Eye** | `getUserMedia({video})` → canvas frames at ~6 fps (JPEG data URL, max 480 px) | `telemetry:frame {jpeg, brightness, w, h}`, `command:snapshot` | synthetic "glass eye" animation + brightness slider |
| **Ear** | `getUserMedia({audio})` → AnalyserNode RMS/peak at 10 Hz | `telemetry:mic {level, peak}` | "clap" button that injects a synthetic peak |
| **Arm** | `DeviceOrientation`/`DeviceMotion` on phones; pointer/touch drag or arrow keys on desktop | `telemetry:motion {x, y, tilt, shake}` | pointer/keys |
| **Voice** | `speechSynthesis` + Web Audio | `command:voice {kind:"roar"|"speak"|"tone", text?, freq?}` | Brain's own speakers |
| **Pulse** | `navigator.vibrate`; screen flash fallback | `command:pulse {pattern}`, `command:ping` | visual pulse on the creature |
| **Heart** (stretch) | `navigator.getBattery` / timer | `telemetry:vitals {level, charging}` | heartbeat timer |

The **Hand** is the product core (PhoneClip): clipboard text and files cross the link
both ways with progress and a clear "sent / received" receipt. Files travel over the
WebRTC data channel (chunked, with backpressure) or BroadcastChannel (structured
clone) in the same-browser demo; cap at ~50 MB per file for V1.

The Brain must also offer **Demo Limb** — a clearly labelled simulated limb inside the
Brain tab (no permissions) so a judge with one tab still sees the whole creature move.

## 5. Reflex engine (the ShortCuts protocol)

Pure functions in `js/reflexes.js`, unit-tested with `node --test`:

```js
evaluate(rules, event, state) -> [{ ruleId, action, payload }]
```

Rules are data: `{id, enabled, trigger:{kind, op, value}, action:{kind, payload}, cooldownMs}`.
Built-ins (all toggleable in a "Reflexes" panel):

1. **Startle** — mic peak > 0.35 → roar (voice growl + pulse + eye flash), 4 s cooldown.
2. **Reach** — |tilt| > 18° → move the creature's arm to that side.
3. **Glow** — eye brightness < 0.22 → eyes glow.
4. **Laugh** — shake magnitude > 14 → speak "It's alive!".
5. **Heartbeat** — every 6 s while any organ is attached → pulse the creature.

Plus one **custom rule** builder: trigger (sound / tilt / dark / shake / button) →
action (roar / purr / laugh / flash / vibrate), with a threshold slider. Persist it.

Every fired reflex appears in the lab log and animates the creature. Actions are
dispatched to the limbs that can perform them; the Brain performs a local fallback.

## 6. The creature and the lab (design bar)

- **Aesthetic:** 19th-century lab meets CRT — near-black background, sickly phosphor
  green, brass/amber accents, bone white; grain and scanlines; hand-drawn stitches.
  Think "operating theatre", not "Halloween party".
- **Creature:** one SVG figure (head, stitched torso, two eyes, mouth, two arms, two
  legs, exposed heart). Each organ attachment animates a stitch + a lightning jolt and
  lights that part. Idle: breathing, eye blinks, heart pulse. Keep it charming, not gory.
- **Layout:** lab bench with the creature centre-stage; left column = organs/limbs;
  right column = reflexes + log; top = title, room code, "Open a Limb" and
  "IT'S ALIVE" buttons. Must work at 390 px wide and on a projector.
- **The big moment:** "IT'S ALIVE" runs a 6-second orchestration — thunder, all eyes
  flash, arms rise, every voice growls, every limb pulses — then the creature settles.
- **Sound:** synth-only. A quiet mains hum, thunder on attach, a growl, a heartbeat.
  Mute by default? No — start muted until the first user gesture (autoplay policy),
  then a visible sound toggle.
- **Copy:** short, dry, laboratory labels ("SPECIMEN 01", "GRAFT ORGAN", "REFLEXES",
  "LAB LOG"). No emoji. No exclamation marks except "IT'S ALIVE".

## 7. Deliverables and acceptance

V1 is accepted when, on a clean browser profile:

1. Opening `index.html` shows the lab and a breathing creature; no console errors.
2. "Open a Limb" opens a second tab in limb mode; both pair automatically by room code.
3. **Clipboard bridge:** text sent from either side appears on the other; copying is a
   one-click action with a clear receipt, and a blocked clipboard degrades visibly.
4. **File bridge:** a dragged/picked file crosses the link and downloads on the other
   side, with progress and a size check.
5. **Cross-device pairing:** the manual WebRTC handshake (offer/answer code; QR if
   implemented) connects a phone browser to the computer browser on the same LAN,
   with no server and no third-party network request. Same-browser tabs remain the
   fastest demo path.
6. Grafting Eye, Ear, Arm, Voice and Pulse each works with real permissions on at
   least one device, and shows a fallback when denied; camera frames reach the Brain.
7. Demo Limb lets a single tab demonstrate every organ without permissions.
8. At least the five built-in reflexes fire from real telemetry and animate/act.
9. "IT'S ALIVE" orchestrates all attached organs for ~6 seconds.
10. Reloading the Brain restores the assembled creature and reflex toggles.
11. No network requests to third-party origins; works from `python3 -m http.server`.
12. `node --test tests/` passes; README has run/test instructions and a Kiro section.
13. `.kiro/` contains a real spec (requirements with acceptance criteria, design,
    tasks), three steering docs, and a dev-checks hook; DEVLOG.md has dated entries.

## 8. Working method

- Start by writing `.kiro/specs/ultimate-connect/requirements.md` (numbered
  requirements + acceptance criteria) and `design.md`; then implement in slices:
  shell → transport → demo limb → real organs → reflexes → creature polish → tests.
- Keep a `DEVLOG.md` line after each slice: date | what changed | why | result.
- Test with `python3 -m http.server 8811` and real browser windows; use
  `node --check` on every JS file and `node --test` for the pure logic.
- Do not stop to ask for permission on scope inside this brief; make the smallest
  polished choice. If a browser API is blocked in the test environment, implement the
  fallback and note it.
- Do not touch `../` (the Magpie bridge). Do not initialize git; the owner handles
  the public repo and deployment.
