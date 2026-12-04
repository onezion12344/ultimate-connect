# Structure steering — ULTIMATE CONNECT

Read this before adding a file. It says where things live and what each file owns, so a
new organ or a new test lands where a future reader will look for it.

## The tree

```
index.html      brain shell: creature SVG, organ slots, control panels
app.js          reads the URL hash, mounts exactly one app (Brain or Limb)
styles.css      :root tokens, two-column grid, limb page, reduced motion
js/             one file per concern, loaded in dependency order by index.html
  util.js       DOM and formatting helpers. No state.
  storage.js    namespaced localStorage, failure-tolerant
  protocol.js   envelope, type registry, validate()                 pure
  transport.js  Bus, BroadcastChannel, Loopback, WebRTC             pure
  reflexes.js   evaluate(rules, event, state), restore()            pure
  audio.js      synthesised sound through Web Audio
  creature.js   SVG state machine: graft, jolt, flash, glow, roar, reach
  organs.js     Eye, Ear, Arm, Voice, Pulse and their fallbacks
  hand.js       createLedger() (pure) plus the HAND panel DOM
  rtc.js        pairing codec, offer/answer, non-trickle ICE
  limb.js       LimbApp: the phone page, and the demo modal's body
  brain.js      BrainApp: limbs, telemetry, reflexes, pairing, lab log
tests/
  protocol.test.mjs  reflexes.test.mjs  hand.test.mjs   node:test, pure modules
  _load.mjs     loads the real js/ files into a vm sandbox for the three above
  smoke.mjs     headless Chrome: boot, pair tabs, receipt, IT'S ALIVE
  pairing.mjs   headless Chrome: two isolated profiles, WebRTC only
tools/          serve.py (threaded, backlog 128), dev-check.mjs, probe.mjs
native/         android/ (Java app, build.sh, deploy, self-tests), mac/ (Swift app)
                README.md for what it does, ARCHITECTURE.md for how halves talk
docs/           BRIEF.md, SUBMISSION-COPY.md, VIDEO-SCRIPT.md, img/
.kiro/          specs/, steering/, hooks/, agents/
```

## Rules

- **One file, one job.** If describing a file needs an "and", it is two files. `hand.js` is
  the deliberate exception: a pure ledger and the panel that renders it change together.
- **`js/` loads in dependency order from `index.html`.** A new file goes after what it uses,
  before what uses it, and must not assume a later file.
- **Lowercase names, one word where possible.** One export per module, named for the file:
  `js/reflexes.js` → `UC.reflexes`, `js/creature.js` → `UC.Creature` (constructor).
- **Tests are named for the module they cover** — `protocol.test.mjs` for `js/protocol.js`.
- **Docs are named by audience:** `BRIEF.md` is the brief, `SUBMISSION-COPY.md` is for the
  judges, `VIDEO-SCRIPT.md` is for the person holding the camera.
- **The two bodies stay separate.** Nothing outside `native/` imports from it, nothing in
  `native/` depends on the web body at runtime.

## Where a new organ goes

An organ is a capability with a sensor or an actuator, so it touches five places in order:

1. **`js/protocol.js`** — the organ enum, plus any `telemetry:` or `command:` type it
   needs, with a bounded field kind per payload value. Update `protocol.md` in the same
   commit.
2. **`js/organs.js`** — the implementation and the fallback it degrades to on a denied
   permission. A capability without a visible fallback is not finished.
3. **`js/limb.js`** — the phone plate: toggle, status line, and its `ORGAN_LABEL` /
   `ORGAN_BLURB` entries.
4. **`index.html`** — a `<g class="slot" data-slot="…">` in the slot row, and the Brain
   panel that shows its state.
5. **`js/brain.js`** — the telemetry handler, any reflex trigger it feeds, and one lab-log
   line so the operator can see it happen.

Then a unit test for any pure logic, an assertion in `tests/smoke.mjs` for visible
behaviour, and a README table row. `creature.js` changes only if a body part moves.
