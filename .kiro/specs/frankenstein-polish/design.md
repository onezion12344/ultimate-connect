# ULTIMATE CONNECT — Design (frankenstein-polish)

This round is a re-skin plus a closing of usability gaps. The protocol, transports, pairing
code format and file-transfer sequence from `.kiro/specs/ultimate-connect/design.md` are
unchanged and remain authoritative. What follows is only what this round decides.

Every value below is taken from the binding "Art direction" block in `.kiro-task.md`. If a
future round wants a different value, it changes `.kiro-task.md` first.

---

## 1. Design tokens

Declared once in `styles.css` under `:root`. No hex literal appears anywhere else in the
stylesheet or in `index.html`; every colour is consumed through the variable.

```css
:root {
  /* ground */
  --lab:        #0b0f0c;   /* page background */
  --panel:      #141a15;   /* specimen plate ground */

  /* ink */
  --bone:       #e8e2d0;   /* body text, creature body */
  --muted:      #9aa39a;   /* secondary text, one-line descriptions */

  /* metal */
  --copper:     #b87333;   /* frames, bolts, borders, stitch seams, focus ring */

  /* states — the only saturated colours */
  --galvanic:   #7cff6b;   /* alive: connected glow, lightning, active organ */
  --rust:       #a8433a;   /* errors only */

  /* derived, defined in terms of the above */
  --line:       color-mix(in srgb, var(--copper) 55%, transparent);
  --line-soft:  color-mix(in srgb, var(--copper) 22%, transparent);
  --rule:       color-mix(in srgb, var(--bone) 12%, transparent);
  --glow:       color-mix(in srgb, var(--galvanic) 45%, transparent);

  /* type */
  --serif: "Iowan Old Style", "Palatino Linotype", Georgia, serif;
  --sans:  system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
  --mono:  ui-monospace, SFMono-Regular, "SF Mono", Menlo, monospace;

  /* geometry */
  --r-plate: 12px;
  --bolt:    8px;    /* bolt head diameter */
  --hit:     44px;   /* minimum hit area */
  --stitch:  6px 4px; /* dash pattern for seams */
}
```

**Rules that follow from the tokens.**

- `--galvanic` is a state, never a surface. It may colour: the connected glow, a lightning
  path, an active organ part, a live dot, a focus ring. It may never colour body text, a
  heading, or a decorative rule.
- `--rust` is a state too. The error *text* uses `--bone` on a `--panel` ground with a
  `--rust` border and a `--rust` glyph, so contrast never depends on rust.
- Nothing is loaded. `--serif` and `--mono` resolve to fonts already on the machine. No
  `@font-face`, no `<link rel=stylesheet>` to a third party.

**Contrast, checked against the actual pairs.**

| Pair | Ratio | Use |
|---|---|---|
| `--bone` on `--lab` | ≈ 14.5:1 | body text (passes AAA) |
| `--bone` on `--panel` | ≈ 13.2:1 | plate titles and body |
| `--muted` on `--panel` | ≈ 6.6:1 | plate description (passes AA) |
| `--copper` on `--lab` | ≈ 4.6:1 | small caps labels, bolt strokes |
| `--rust` on `--panel` | ≈ 3.6:1 | borders and glyphs only, never text |
| `--galvanic` on `--lab` | ≈ 13.9:1 | status readouts, live dots |

`--muted` on `--lab` lands at ≈ 7.2:1 and is safe for secondary copy. `--copper` is not used
as text on `--panel` (≈ 4.2:1, borderline); labels on plates use `--muted` and borrow copper
only for the frame.

**Type scale.** One ladder, no ad-hoc sizes.

| Token role | Family | Size | Tracking | Case |
|---|---|---|---|---|
| Page title | `--serif` | 28 / 22 px | .01em | sentence |
| Plate title | `--serif` | 17 / 16 px | .01em | sentence |
| Small caps label | `--sans` | 11 px | .18em | uppercase |
| Body / description | `--sans` | 14 / 13 px | 0 | sentence |
| Data, codes, log | `--mono` | 12–13 px | .02em | as-is |
| Status plate | `--serif` | 15–20 px | .22em | uppercase |

Inputs are 16 px so iOS does not zoom (R5).

---

## 2. SVG composition — the operating table

One inline `<svg viewBox="0 0 420 300" role="img">` in `index.html`. One `id`, one
`<title>`, one `<desc>`, `aria-hidden="true"` on every purely decorative glyph.

Layers, back to front:

```
lab backdrop      vignette gradient, two flickering lamp glows (max one animating)
tesla-left        coil: copper winding, base, electrode cap            (class .coil)
tesla-right       mirror of the left                                   (class .coil)
stroke            the lightning path, hidden until connected           (class .bolt)
table             slab at y≈236, 6px copper edge, two trestles, strap lines
body              torso + head, bone fill, subtle stitched shading
seams             copper dashed paths with cross ticks at 6 joins
bolts-neck        two bolt heads left and right of the neck            (class .bolt-neck)
organ slots       <g class="slot" data-slot="…">, one per organ
graft aura        per-slot radial glow, opacity 0 until active
eyes              two lids + pupils, closed by default, open when connected
plate-status      not SVG: an HTML element, see §4
```

**Stitch seams.** One reusable path definition, `#seam`, a straight run with two cross ticks:

```
M0,0 L48,0          the seam
M12,-4 L16,4        tick
M34,-4 L38,4        tick
```

Drawn with `stroke: var(--copper); stroke-width: 1.25; stroke-dasharray: 6 4;
stroke-linecap: round; opacity: .75`. Six placements: shoulder L, shoulder R, wrist L,
wrist R, hip L, hip R. A seam turns `--galvanic` for 900 ms when its organ fires, then
eases back — that is the "used" signal from R1.

**Neck bolts.** Two 8 px circles centred on the neck at `(196,96)` and `(224,96)`. Ring 2 px
`--copper`, inner fill `--panel`, a 1 px highlight arc so they read as metal. Bolts are
persistent scaffolding, not an alive state: they stay copper when connected.

**Organ slots.** The existing five names are kept so `js/creature.js` keeps working
unchanged; two are added.

| Slot (`data-slot`) | Part drawn | Organ | Body location |
|---|---|---|---|
| `hand` | forearm + open palm | Hand (clipboard, files) | left of the table, wrist seam |
| `eye` | lid, iris, socket rim | Eye (camera, snapshot) | head, left side |
| `ear` | shell + helix | Voice (speak) — listens/speaks pair | head, right side |
| `arm` | upper arm + elbow | Demo Limb (the grafted limb) | right of the table |
| `voice` | jaw + mouth line | Voice (speak) | head, centre-low |
| `link` *(new)* | copper nerve bundle running from neck down the torso | Link (open URL) | torso, spine |
| `ping` *(new)* | small electrode stub on the chest | Ping (vibrate/flash) | chest, below the ribs |

Reflexes is the **heart**, drawn at `(210,170)` inside the torso and addressed by
`.organ-heart` rather than a `data-slot`: it is never "grafted", it is intrinsic, so it gets
no graft aura and no slot plumbing. It beats (`beat` keyframe, 1.1 s) while any reflex rule
is armed, and stills when none are.

**Per-slot state classes** (set by `js/creature.js`, cleared by `settle()`):

| Class | Meaning | Visual |
|---|---|---|
| `is-available` | capability present on the pair | part at 70 % opacity, copper rim |
| `is-active` | capability in use now | galvanic fill, graft aura at .35 |
| `is-used` | fired in the last 900 ms | seam + part flash galvanic, then decay |
| `is-absent` | capability unavailable | 30 % opacity, dashed rim |
| *(none)* | never grafted | part hidden |

The plate and the body must agree (R7 last criterion): `BrainApp` is the single source of
truth for organ state, and both the plate and the slot read from it.

---

## 3. Layout grid

Two breakpoints, one content column. The page never scrolls horizontally.

```
≥ 1080px  desktop
┌──────────────────────────────────────────────────────────┐
│ header: title · status plate · room code                 │
├─────────────────────────┬────────────────────────────────┤
│                         │  plates, 2 columns             │
│  creature stage         │  ┌────────┐ ┌────────┐         │
│  ≈ 45% (min 380px)      │  │ HAND   │ │ EYE    │         │
│  sticky, top: 24px      │  └────────┘ └────────┘         │
│                         │  ┌────────┐ ┌────────┐         │
│  guide (first run only) │  │ VOICE  │ │ LINK   │         │
│                         │  └────────┘ └────────┘         │
│                         │  ┌────────┐ ┌────────┐         │
│                         │  │ PING   │ │ REFLEX │         │
│                         │  └────────┘ └────────┘         │
│                         │  ┌──────────────────┐          │
│                         │  │ DEMO LIMB        │          │
│                         │  └──────────────────┘          │
└─────────────────────────┴────────────────────────────────┘
gap 20px · plate min 240px · page padding 24px · max-width 1400px

< 1080px  single column
header → creature as a compact header band (viewBox unchanged,
max-height 190px, table cropped by overflow) → guide → plates
gap 14px · page padding 16px

= 360px  the constrained case
padding 12px · plate padding 12px · one column · every control ≥ 44px
```

```css
.stage  { display: grid; grid-template-columns: minmax(380px, 45%) 1fr; gap: 20px;
          max-width: 1400px; margin-inline: auto; padding: 24px; align-items: start; }
.stage__hero { position: sticky; top: 24px; }
.plates { display: grid; grid-template-columns: repeat(2, minmax(240px, 1fr)); gap: 16px; }
.plate--wide { grid-column: 1 / -1; }          /* DEMO LIMB */

@media (max-width: 1079px) {
  .stage  { grid-template-columns: 1fr; padding: 16px; gap: 14px; }
  .stage__hero { position: static; }
  .plates { grid-template-columns: 1fr; }
}
@media (max-width: 400px) {
  .stage  { padding: 12px; }
  .plate  { padding: 12px; }
}
```

Overflow is a hard assertion, not a hope: `tests/smoke.mjs` measures
`document.documentElement.scrollWidth <= window.innerWidth` at 360 and 1440.

---

## 4. The connect moment — timeline

Driven by one function, `creature.connect()`, which sets classes in sequence and returns a
promise. Total run 4.6 s including the first breath; the *strike* itself is the 600 ms the
art direction names.

```
t=0        .is-strike      two coils flare; #bolt path draws itself (stroke-dashoffset
                           1 → 0 over 600ms, ease-out); screen takes one 90ms green flash
                           at .06 alpha; audio thunder if a gesture has already occurred
t=600      .is-strike off  bolt fades 220ms; coils settle
t=620      .is-eyes-open   pupils scale 0 → 1 over 260ms, lids rotate open
t=700      .is-breathing   chest scaleY 1 → 1.035, 4s cycle, ease-in-out, infinite
t=880      plate            text becomes "IT'S ALIVE", small caps, letters fade in
                           left → right via a 320ms stagger of 40ms per character
t=4600     settled          classes remain: is-eyes-open, is-breathing, is-connected
```

**Disconnect** reverses in 400 ms: breathing stops, eyes close, plate returns to
`AWAITING CURRENT`, glow decays to 0.

**Reduced motion.** `creature.connect()` checks
`matchMedia("(prefers-reduced-motion: reduce)")` first. If set, it applies
`.is-connected` and `.is-eyes-open` with **no** keyframe work: one static glow at
`box-shadow: 0 0 24px var(--glow)` on the body group, eyes drawn already open, plate text
set immediately. No bolt path, no flash, no stagger. This is a branch inside the same
function, not a separate code path, so the two can never drift.

**Once per connection.** `connect()` is idempotent while `.is-connected` is present; it
returns early. A reconnect after a drop replays the strike, which is correct — the body is
being brought back.

---

## 5. QR pairing

**Scope.** A QR code is a convenience for one case: the phone link fits in a screen full of
squares. It is not the pairing mechanism, and its absence is not a failure. Copy-paste
remains the primary path, and it is the only path on a desktop with no camera.

**Vendoring.** One file, `js/vendor/qrcode.min.js`, a small MIT-licensed QR encoder that
outputs a `Uint8Array` matrix and nothing else — no DOM, no canvas, no network, no fonts.
It is checked in with its `LICENSE` header comment preserved and its version pinned in
`js/vendor/README.md` (one paragraph: name, version, license, what we use it for). Classic
`<script>` tag in `index.html` after `js/util.js`; it attaches `window.UCQR`. It is the only
third-party code in the repo, and the product rule "no third-party request at runtime" is
satisfied because the bytes are local.

**The gate.**

```js
const url = location.origin + location.pathname;   // e.g. https://…/index.html?limb=1#room=ABCD
const fits = url.length <= 1200;                   // character budget, see below
```

`1200` characters is the budget, not the QR version. At error-correction level M, 1200 URL
characters land inside a version-25-ish symbol, which renders at ~4 px per module in a 260 px
box — still scannable across a desk, and comfortably inside what the vendored encoder
supports. Practical pairing URLs here are ~70 characters (an origin plus `?limb=1#room=ABCD`),
so the gate exists for the abnormal case: a very long GitHub Pages path, a `file://` path, or
a future query string carrying state.

Behaviour:

- `url.length <= 1200` → render the QR at 260 px with a `--bone` light field and `--lab`
  modules (a QR is one of the few places an inverse palette is allowed, because scanners
  expect light-on-dark only if the quiet zone and contrast are met — so we draw light
  modules on a light ground: `--bone` ground, `--lab` modules, `--galvanic` reserved for the
  "scanned" confirmation).
- `url.length > 1200` → render no QR, and print one sentence: *"The pairing link is too long
  for a QR code — copy it below."*
- No camera, no permission, no scanning library. The phone's own camera app does the scan.

**Copy buttons.** One shared helper in `js/util.js`, `copyToClipboard(text, label)`: tries
`navigator.clipboard.writeText`, falls back to a hidden textarea plus `document.execCommand`,
and on refusal selects the text and returns a message telling the user to copy manually.
Every call site gets a 44 px button, a visible `Copied` state for 1.6 s, and one lab log
line. Nothing is silent.

**Plain-English errors.** One table, one function, one place to edit:

```js
const MESSAGES = {
  bad_room:      "That code doesn't look right. A code is four letters, like KQZP.",
  room_expired:  "That code has gone stale. Ask the computer for a fresh one.",
  not_same_net:  "The two devices can't reach each other. Put them on the same Wi-Fi.",
  no_camera:     "The camera is blocked. Allow camera access for this page and reload.",
  no_clipboard:  "This browser won't let the page copy. The code is selected — press ⌘C.",
  no_speech:     "This device has no voice installed. The line is shown on screen instead.",
  offer_stale:   "The pairing code was made by an older page. Reload both tabs.",
};
```

Each message names the cause and the next action. No error text is generated by
concatenation at the call site.

---

## 6. First-run guide

A single `<section class="guide">` with three numbered steps, shown when
`localStorage["uc.guideSeen"]` is absent and hidden permanently once dismissed or once the
first limb welcomes. It sits inside the hero column on desktop and directly under the compact
header on phone, so it never covers a plate. Step 3 carries the connect control itself —
the guide does not describe an action the user still has to hunt for — and it links the Demo
Limb for the one-device judge.

---

## 7. Property-based testing

**No new dependency.** A `fast-check` install would add a package, a lockfile and a supply
chain to a repo whose whole argument is that it has neither. Instead, `tests/gen.mjs` exports
a small generator library, and the properties live in `tests/property.test.mjs`, run by
`node --test` under the existing `npm test`.

```js
// tests/gen.mjs — deterministic, seeded, shrinking
export function rng(seed)          // mulberry32 → () => float in [0,1)
export function int(r, lo, hi)
export function pick(r, arr)
export function ascii(r, len)      // printable ASCII
export function bytes(r, len)      // Uint8Array, 0–255
export function message(r, opts)   // a valid envelope for a random type
export function badMessage(r)      // a plausible but invalid envelope
export function forAll(seed, gens, body)  // runs N cases, shrinks on failure
```

`forAll` runs a fixed 200 cases per property per run — deterministic, fast, no flake. On a
failure it re-runs with the seed printed, then shrinks by halving string lengths and clamping
numbers downward until the input is minimal, and reports `{seed, case, shrunk}`. The suite
asserts on `seed`, so a CI failure is always reproducible locally with one command.

**Properties.**

| # | Property | Module |
|---|---|---|
| P1 | `decodePairingCode(encode(x))` round-trips for random valid payloads | `js/rtc.js` |
| P2 | `decodePairingCode(arbitraryBytes)` never throws, always returns `{ok, reason?}` | `js/rtc.js` |
| P3 | `validate(randomObject)` never throws | `js/protocol.js` |
| P4 | a mutated valid message with an out-of-range bounded field is rejected | `js/protocol.js` |
| P5 | `command:link` accepts only `http(s)` | `js/protocol.js` |
| P6 | room codes are always 4 chars from the reduced alphabet | `js/protocol.js` |
| P7 | chunking a random payload and reassembling yields the original bytes | `js/hand.js` |
| P8 | a reflex rule set fires each matching rule exactly once per event | `js/reflexes.js` |

P3–P6 are the ones that matter in front of a judge: they are the code paths that receive
bytes from a stranger.

---

## 8. Testing

| Command | What it proves | Where |
|---|---|---|
| `npm test` | unit + property suite: protocol, reflexes, hand, codec, generators | `tests/*.test.mjs` |
| `npm run test:smoke` | boots the page headless, asserts no console errors, checks both breakpoints for horizontal overflow, asserts every control has an accessible name and a ≥44 px hit area | `tests/smoke.mjs` |
| `npm run test:pairing` | two isolated browser profiles, WebRTC only, real offer/answer paste | `tests/pairing.mjs` |
| `npm run check` | `node --check` on every `js/` file, then the unit suite | `tools/dev-check.mjs` |

All four must pass before every commit (hard rule in `.kiro-task.md`). The smoke test gains
three assertions this round: `scrollWidth <= innerWidth` at 360 and at 1440, no interactive
element smaller than 44 px, and a non-empty accessible name on every button. The hook in
`.kiro/hooks/` runs `npm test` on save of anything under `js/` or `tests/`.

---

## 9. File map for this round

```
styles.css                    rewritten against §1 tokens (§1, §3)
index.html                    SVG table + slots (§2), guide (§6), QR mount (§5)
js/creature.js                connect()/disconnect() timeline (§4), slot state classes
js/brain.js                   guide gate, plate↔slot state, MESSAGES, QR gate
js/limb.js                    phone layout, 44px targets, pairing-first order
js/util.js                    copyToClipboard() with fallback (§5)
js/vendor/qrcode.min.js       vendored MIT encoder, matrix only (§5)   [new]
js/vendor/README.md           name, version, license, purpose         [new]
tests/gen.mjs                 seeded generators + forAll + shrink     [new]
tests/property.test.mjs       P1–P8                                   [new]
tests/smoke.mjs               + overflow and hit-area assertions
native/                       merged native body (R9)                  [new]
docs/SUBMISSION-COPY.md       English Devpost fields (R10)
docs/VIDEO-SCRIPT.md          ≤2:45 shot list with time codes (R10)
.kiro/steering/tech.md        stack, commands, invariants              [new]
.kiro/steering/structure.md   directories and what belongs in each    [new]
.kiro/agents/reviewer.md      accessibility + protocol-test reviewer   [new]
```

## 10. Risks and the calls already made

- **Vendored QR is a dependency.** Accepted, bounded: matrix-only, no DOM, pinned version,
  license header intact, one file, and the feature is optional by design (§5 gate).
- **SVG size on a 360 px phone.** The table is cropped, not scaled to illegibility; the
  organs stay above 16 px each so the "stitched from parts" reading survives.
- **Green restraint vs. "make it obvious".** The plate text, not the glow, carries the
  meaning. `IT'S ALIVE` in `--bone` on `--panel` reads at 13.2:1; the green is the mood and
  the confirmation, never the information.
- **Two bodies, one story.** `native/` is merged as evidence, not as scope: the web body
  stays the deliverable the demo runs on.
