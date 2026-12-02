# Design steering — ULTIMATE CONNECT

Read this before touching `styles.css`, `js/creature.js`, or any markup. It records
the visual system and the reasons behind it so the next change does not fight it.

## The room

An operating theatre at night: near-black ground, one accent, instruments that
glow faintly and do not shout. The creature sits in a pool of light; the controls
sit in panels beside it.

```
--bg      #060a09   near-black, slightly green
--panel   #0c1413   panel ground
--line    #1d2e2a   hairlines
--ink     #d8e6e1   primary text
--ink-2   #8fa7a1   secondary text
--ink-3   #5f7570   tertiary, labels
--accent  #7dfcc0   the only saturated colour: alive, success, focus
--warn    #e8c07d   stale, blocked, needs attention
--bad     #e88a7d   failure
```

Rules:

- **One accent.** `--accent` means *alive / succeeded / focus*. Never use it for
  decoration. A second saturated hue would end the restraint that makes it read.
- **Legibility over mood.** `--ink-3` is for labels only, never for content the
  operator must act on.
- **Hairlines, not shadows.** Depth comes from 1px borders and a dark gradient
  inside a panel, plus one soft shadow under floating surfaces. No drop-shadow
  soup.

## Type

- UI chrome: system sans, 11–13px, uppercase with `letter-spacing: .12–.22em`
  for labels and buttons.
- Data: `ui-monospace` everywhere a value, code, byte count, timestamp or log line
  appears. Numbers must be monospaced or the log jitters as it fills.
- Body/help copy: 10.5–11px mono in `--ink-3`. Small and quiet, never 9px.

## Layout

Two columns above 980px: creature stage (sticky) and a stack of control panels.
One column below. Panels are independent cards; the page must never require
horizontal scrolling.

## The creature

SVG, drawn in `index.html`, animated by class toggles from `js/creature.js`.
States are additive and transient: `is-jolt`, `is-flash`, `is-glow`, `is-roar`,
`is-reach-left`, `is-reach-right`, `is-arms-up`. `settle()` clears them all.

- Breathing is ambient and always on; every other state is an event.
- Organ slots are the assembly readout: `attached` (live limb) and `remembered`
  (restored from memory, no limb behind it). Those two must stay visually distinct
  — a remembered organ is a claim about the past, not a live connection.
- Reduced motion: state changes still apply, animation does not. Every verb in
  `creature.js` honours `prefers-reduced-motion`.

## Overlays

The Demo Limb is a **modal**: full-viewport backdrop, centred card, Escape and
backdrop click dismiss, focus moved into the card. It was a corner drawer and it
covered REFLEXES and LAB LOG on a laptop. Do not reintroduce a floating panel over
the control column.

## Phone limb

The limb page is one column, sized for 390px. Rules that matter there:

- Pairing appears **first**, above the organ controls. An unpaired limb is inert,
  so the way to pair it comes before everything else.
- Inputs are 16px, or iOS zooms the page on focus and the layout appears broken.
- Touch targets ≥ 40px.
- No control may be pushed off-screen. The pairing test asserts
  `scrollWidth <= innerWidth` at 390px.

## Accessibility

Keyboard-operable controls, `:focus-visible` rings in `--accent`, `aria-live` on
the log and the pairing status, `aria-pressed` on toggles, `aria-modal` on the
demo card, and a `role="status"` region for pairing outcomes. Every sound event
also writes a line to the lab log, so nothing is communicated by audio alone.
