/**
 * Creature verbs — strike and awake.
 *
 * `js/creature.js` is the one module in `js/` that is mostly DOM, so it is tested
 * against a fake root rather than a real one: the contract is about which classes
 * land on the root and when they come off, and that is observable without a
 * browser. The SVG itself is checked by `tests/smoke.mjs`, which loads the real
 * page in Chrome.
 *
 * Two things are pinned here because they are easy to get wrong later:
 *   - `settle()` clears every transient state but must NOT close the eyes. Awake
 *     is the body's condition, not an event, and RESET BODY calls settle() before
 *     it decides what the body's condition should be.
 *   - The reduced-motion path still reports the strike; it only shortens it.
 */
import test from "node:test";
import assert from "node:assert/strict";
import { loadModules } from "./_load.mjs";

const UC = loadModules(["util", "creature"]);
const SLOTS = ["hand", "eye", "ear", "arm", "voice", "link", "ping"];

function fakeClassList() {
  const set = new Set();
  return {
    add(...names) { names.forEach((name) => set.add(name)); },
    remove(...names) { names.forEach((name) => set.delete(name)); },
    contains(name) { return set.has(name); },
    toggle(name, on) { if (on) set.add(name); else set.delete(name); },
    get size() { return set.size; },
    toArray() { return Array.from(set); }
  };
}

function fakeSlot(name) {
  return { getAttribute: (key) => (key === "data-slot" ? name : null), classList: fakeClassList() };
}

/** The smallest root creature.js accepts: classList, two query selectors, a rect. */
function fakeRoot() {
  const slots = SLOTS.map(fakeSlot);
  return {
    classList: fakeClassList(),
    querySelector: () => null,
    querySelectorAll: (selector) => (selector === ".slot" ? slots : []),
    getBoundingClientRect: () => ({ width: 400, height: 360, top: 0, left: 0 }),
    slots
  };
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

test("strike pulses is-strike on the root and lets it go", async () => {
  const root = fakeRoot();
  const creature = new UC.Creature(root);

  creature.strike();
  assert.equal(root.classList.contains("is-strike"), true, "the arc must show at once");

  await sleep(750);
  assert.equal(root.classList.contains("is-strike"), false, "the strike is 600 ms, not a state");
});

test("strike can fire twice: the second call restarts the pulse", async () => {
  const root = fakeRoot();
  const creature = new UC.Creature(root);

  creature.strike();
  await sleep(300);
  creature.strike();
  await sleep(300);

  assert.equal(root.classList.contains("is-strike"), true,
    "the second strike must still be running after the first one would have ended");

  await sleep(450);
  assert.equal(root.classList.contains("is-strike"), false);
});

test("strike under reduced motion shows the arc longer, unmoving", async () => {
  const root = fakeRoot();
  const creature = new UC.Creature(root).setReduced(true);

  creature.strike();
  assert.equal(root.classList.contains("is-strike"), true,
    "reduced motion changes the duration, not whether the event is visible");

  await sleep(320);
  assert.equal(root.classList.contains("is-strike"), true,
    "a static arc that vanished in 260 ms would report nothing");

  await sleep(700);
  assert.equal(root.classList.contains("is-strike"), false);
});

test("awake(true) opens the body and starts the breath", () => {
  const root = fakeRoot();
  const creature = new UC.Creature(root);

  assert.equal(creature.isAwake(), false, "a new body is not awake");
  assert.equal(root.classList.contains("is-awake"), false);

  creature.awake(true);
  assert.equal(creature.isAwake(), true);
  assert.equal(root.classList.contains("is-awake"), true);
  assert.equal(root.classList.contains("breath"), true);
});

test("awake(false) closes the body and stills the breath", () => {
  const root = fakeRoot();
  const creature = new UC.Creature(root).awake(true);

  creature.awake(false);
  assert.equal(creature.isAwake(), false);
  assert.equal(root.classList.contains("is-awake"), false);
  // The `breath` class stays: the stylesheet animates `.breath.is-awake`, so a
  // closed body is still and there is only one switch for the breath.
  assert.equal(root.classList.contains("breath"), true,
    "breath is ambient scaffolding; is-awake is what gates it");
});

test("awake is held, not pulsed", async () => {
  const root = fakeRoot();
  const creature = new UC.Creature(root).awake(true);

  await sleep(50);
  assert.equal(root.classList.contains("is-awake"), true, "nothing times the awake state out");
});

test("settle clears the transient states but leaves the body awake", () => {
  const root = fakeRoot();
  const creature = new UC.Creature(root).awake(true);

  creature.strike();
  creature.jolt();
  creature.setReduced(true);
  creature.glow(100);

  creature.settle();

  for (const name of ["is-strike", "is-jolt", "is-glow", "is-flash", "is-roar",
    "is-reach-left", "is-reach-right", "is-arms-up"]) {
    assert.equal(root.classList.contains(name), false, name + " must be cleared");
  }
  assert.equal(root.classList.contains("is-awake"), true,
    "settle() is not a reset: the body stays awake until awake(false)");
});

test("strike and awake are no-ops without a root", () => {
  const creature = new UC.Creature(null);
  assert.doesNotThrow(() => creature.strike());
  assert.doesNotThrow(() => creature.awake(true));
  assert.doesNotThrow(() => creature.awake(false));
  assert.equal(creature.isAwake(), false);
});

test("all seven organ slots are tracked, including link and ping", () => {
  const root = fakeRoot();
  const creature = new UC.Creature(root);

  creature.graft(["hand", "link"], ["eye"]);
  assert.equal(root.slots.find((s) => s.getAttribute("data-slot") === "hand")
    .classList.contains("attached"), true);
  assert.equal(root.slots.find((s) => s.getAttribute("data-slot") === "link")
    .classList.contains("attached"), true, "link is a real slot even before the organ ships");
  assert.equal(root.slots.find((s) => s.getAttribute("data-slot") === "eye")
    .classList.contains("remembered"), true);
  assert.equal(root.slots.find((s) => s.getAttribute("data-slot") === "ping")
    .classList.contains("attached"), false);

  creature.ungraft();
  assert.ok(root.slots.every((s) => !s.classList.contains("attached") &&
    !s.classList.contains("remembered")), "ungraft clears every slot");
});
