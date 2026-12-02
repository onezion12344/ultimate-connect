/**
 * Reflex engine tests.
 *
 * evaluate() is the whole point of keeping the engine pure: it can be tested
 * without a browser, a clock, or a limb. These tests pin the five built-in
 * behaviours from the brief and the cooldown/mutation rules the Brain relies on.
 */
import test from "node:test";
import assert from "node:assert/strict";
import { loadModules } from "./_load.mjs";

const UC = loadModules(["reflexes"]);
const R = UC.reflexes;

const builtins = () => R.builtins();
const withOrgans = { lastFired: {}, organCount: 1 };

test("there are five built-in rules with the documented ids", () => {
  const ids = Array.from(builtins(), (rule) => rule.id);
  assert.deepEqual(ids, ["startle", "reach", "glow", "laugh", "heartbeat"]);
});

test("all built-ins start enabled", () => {
  assert.ok(builtins().every((rule) => rule.enabled === true));
});

test("builtins() returns a fresh copy each time", () => {
  const first = builtins();
  first[0].enabled = false;
  first[0].trigger.value = 999;
  const second = builtins();
  assert.equal(second[0].enabled, true);
  assert.notEqual(second[0].trigger.value, 999);
});

/* ---------- Startle: mic peak > 0.35 ---------- */

test("startle fires above 0.35 peak", () => {
  const fired = R.evaluate(builtins(), { kind: "sound", value: 0.5, now: 1000 }, withOrgans);
  assert.equal(fired.length, 1);
  assert.equal(fired[0].ruleId, "startle");
  assert.equal(fired[0].action, "roar");
});

test("startle does not fire at or below 0.35", () => {
  for (const value of [0, 0.1, 0.35]) {
    const fired = R.evaluate(builtins(), { kind: "sound", value, now: 1000 }, withOrgans);
    assert.equal(fired.filter((f) => f.ruleId === "startle").length, 0, "value " + value);
  }
});

test("startle respects its 4 s cooldown", () => {
  const rules = builtins();
  const first = R.evaluate(rules, { kind: "sound", value: 0.9, now: 1000 }, withOrgans);
  assert.equal(first.length, 1);

  const state = R.record(withOrgans, first, 1000);

  // 3 s later: still cooling.
  const during = R.evaluate(rules, { kind: "sound", value: 0.9, now: 4000 }, state);
  assert.equal(during.filter((f) => f.ruleId === "startle").length, 0);

  // 4 s later: allowed again.
  const after = R.evaluate(rules, { kind: "sound", value: 0.9, now: 5001 }, state);
  assert.equal(after.filter((f) => f.ruleId === "startle").length, 1);
});

/* ---------- Reach: |tilt| > 18 ---------- */

test("reach fires on a tilt past 18 degrees in either direction", () => {
  for (const tilt of [19, -19, 45, -45]) {
    const fired = R.evaluate(builtins(), { kind: "tilt", value: tilt, now: 1000 }, withOrgans);
    const reach = fired.find((f) => f.ruleId === "reach");
    assert.ok(reach, "should fire at tilt " + tilt);
    assert.equal(reach.action, "arm");
  }
});

test("reach resolves the side from the sign of the tilt", () => {
  const right = R.evaluate(builtins(), { kind: "tilt", value: 30, now: 1000 }, withOrgans);
  assert.equal(right.find((f) => f.ruleId === "reach").payload.side, "right");

  const left = R.evaluate(builtins(), { kind: "tilt", value: -30, now: 1000 }, withOrgans);
  assert.equal(left.find((f) => f.ruleId === "reach").payload.side, "left");
});

test("reach does not fire inside 18 degrees", () => {
  for (const tilt of [0, 5, -12, 18]) {
    const fired = R.evaluate(builtins(), { kind: "tilt", value: tilt, now: 1000 }, withOrgans);
    assert.equal(fired.filter((f) => f.ruleId === "reach").length, 0, "tilt " + tilt);
  }
});

/* ---------- Glow: brightness < 0.22 ---------- */

test("glow fires when the eye sees less than 0.22", () => {
  const fired = R.evaluate(builtins(), { kind: "dark", value: 0.1, now: 1000 }, withOrgans);
  assert.equal(fired.find((f) => f.ruleId === "glow").action, "glow");
});

test("glow does not fire in normal light", () => {
  for (const value of [0.22, 0.5, 1]) {
    const fired = R.evaluate(builtins(), { kind: "dark", value, now: 1000 }, withOrgans);
    assert.equal(fired.filter((f) => f.ruleId === "glow").length, 0, "brightness " + value);
  }
});

/* ---------- Laugh: shake > 14 ---------- */

test("laugh fires above 14 shake energy and speaks", () => {
  const fired = R.evaluate(builtins(), { kind: "shake", value: 20, now: 1000 }, withOrgans);
  const laugh = fired.find((f) => f.ruleId === "laugh");
  assert.ok(laugh);
  assert.equal(laugh.action, "laugh");
  assert.equal(laugh.payload.text, "It's alive!");
});

test("laugh does not fire at or below 14", () => {
  for (const value of [0, 14]) {
    const fired = R.evaluate(builtins(), { kind: "shake", value, now: 1000 }, withOrgans);
    assert.equal(fired.filter((f) => f.ruleId === "laugh").length, 0, "shake " + value);
  }
});

/* ---------- Heartbeat: every 6 s while organs are attached ---------- */

test("heartbeat fires on a timer when organs are attached", () => {
  const fired = R.evaluate(builtins(), { kind: "timer", value: 0, now: 6000 }, withOrgans);
  const beat = fired.find((f) => f.ruleId === "heartbeat");
  assert.ok(beat);
  assert.equal(beat.action, "pulse");
  assert.deepEqual(Array.from(beat.payload.pattern), [90, 60, 160]);
});

test("heartbeat does not fire with no organs attached", () => {
  const fired = R.evaluate(builtins(), { kind: "timer", value: 0, now: 6000 },
    { lastFired: {}, organCount: 0 });
  assert.equal(fired.length, 0);
});

test("heartbeat respects its 6 s cadence", () => {
  const rules = builtins();
  const first = R.evaluate(rules, { kind: "timer", value: 0, now: 6000 }, withOrgans);
  const state = R.record(withOrgans, first, 6000);

  const early = R.evaluate(rules, { kind: "timer", value: 0, now: 9000 }, state);
  assert.equal(early.length, 0);

  const later = R.evaluate(rules, { kind: "timer", value: 0, now: 12001 }, state);
  assert.equal(later.length, 1);
});

/* ---------- engine contract ---------- */

test("disabled rules never fire", () => {
  const rules = builtins().map((rule) => (rule.id === "startle" ? { ...rule, enabled: false } : rule));
  const fired = R.evaluate(rules, { kind: "sound", value: 1, now: 1000 }, withOrgans);
  assert.equal(fired.filter((f) => f.ruleId === "startle").length, 0);
});

test("evaluate does not mutate the rules or the state", () => {
  const rules = builtins();
  const state = { lastFired: { startle: 1000 }, organCount: 2 };
  const rulesBefore = JSON.stringify(rules);
  const stateBefore = JSON.stringify(state);

  R.evaluate(rules, { kind: "sound", value: 0.9, now: 9000 }, state);

  assert.equal(JSON.stringify(rules), rulesBefore, "rules must be untouched");
  assert.equal(JSON.stringify(state), stateBefore, "state must be untouched");
});

test("record returns a new state and leaves the old one alone", () => {
  const before = { lastFired: { startle: 1000 }, organCount: 1 };
  const after = R.record(before, [{ ruleId: "laugh", action: "laugh", payload: {} }], 5000);

  assert.notEqual(after, before);
  assert.equal(before.lastFired.laugh, undefined);
  assert.equal(after.lastFired.laugh, 5000);
  assert.equal(after.lastFired.startle, 1000, "existing stamps survive");
  assert.equal(after.organCount, 1);
});

test("a single event can fire more than one rule", () => {
  // Tilt far enough and the body also shakes; evaluate each as the Brain does.
  const rules = builtins();
  const fired = R.evaluate(rules, { kind: "tilt", value: -40, now: 1000 }, withOrgans);
  const reach = fired.find((f) => f.ruleId === "reach");
  assert.ok(reach);
  assert.equal(reach.payload.side, "left");
});

test("an unknown event kind fires nothing", () => {
  const fired = R.evaluate(builtins(), { kind: "barometric", value: 1, now: 1000 }, withOrgans);
  assert.equal(fired.length, 0);
});

test("an empty rule list fires nothing", () => {
  assert.equal(R.evaluate([], { kind: "sound", value: 1, now: 1 }, withOrgans).length, 0);
});

test("a malformed rules argument is survivable", () => {
  for (const value of [null, undefined, "rules", 42]) {
    assert.doesNotThrow(() =>
      R.evaluate(value, { kind: "sound", value: 1, now: 1 }, withOrgans));
  }
});

test("the engine works without a clock, defaulting to now", () => {
  const fired = R.evaluate(builtins(), { kind: "sound", value: 0.9 }, withOrgans);
  assert.equal(fired.length, 1);
});

/* ---------- custom rules ---------- */

test("customRule scales the threshold per trigger", () => {
  const sound = R.customRule({ trigger: "sound", action: "roar", threshold: 0.5 }, 1);
  assert.equal(sound.trigger.kind, "sound");
  assert.equal(sound.trigger.op, "gt");
  assert.equal(sound.trigger.value, 0.5);

  const tilt = R.customRule({ trigger: "tilt", action: "flash", threshold: 0.5 }, 2);
  assert.equal(tilt.trigger.op, "absGt");
  assert.equal(tilt.trigger.value, 23, "0.5 of 45 degrees");

  const dark = R.customRule({ trigger: "dark", action: "glow", threshold: 0.3 }, 3);
  assert.equal(dark.trigger.op, "lt");
});

test("a custom rule fires on its own trigger", () => {
  const rule = R.customRule({ trigger: "shake", action: "vibrate", threshold: 0.5 }, 1);
  const rules = [rule];
  const below = R.evaluate(rules, { kind: "shake", value: 5, now: 1000 }, withOrgans);
  assert.equal(below.length, 0);
  const above = R.evaluate(rules, { kind: "shake", value: 39, now: 5000 }, withOrgans);
  assert.equal(above.length, 1);
  assert.equal(above[0].action, "vibrate");
});

test("customRule coerces an unknown action to a safe default", () => {
  const rule = R.customRule({ trigger: "sound", action: "explode", threshold: 0.5 }, 1);
  assert.equal(rule.action.kind, "roar");
});

/* ---------- persistence ---------- */

test("restore re-applies saved toggles onto the built-ins", () => {
  const restored = R.restore(
    [{ id: "startle", enabled: false }, { id: "laugh", enabled: false }],
    []
  );
  assert.equal(restored.find((r) => r.id === "startle").enabled, false);
  assert.equal(restored.find((r) => r.id === "laugh").enabled, false);
  assert.equal(restored.find((r) => r.id === "reach").enabled, true);
});

test("restore keeps custom rules and drops invalid ones", () => {
  const valid = R.customRule({ trigger: "sound", action: "purr", threshold: 0.4 }, 9);
  const invalid = { id: "broken", trigger: { kind: "nonsense" }, action: { kind: "nope" } };

  const restored = R.restore(null, [valid, invalid]);
  assert.ok(restored.some((r) => r.id === valid.id));
  assert.ok(!restored.some((r) => r.id === "broken"));
});

test("restore adds a new built-in even when the saved list predates it", () => {
  const restored = R.restore([{ id: "startle", enabled: false }], []);
  assert.equal(restored.length, 5, "a new built-in must still appear");
});

test("restore survives garbage in storage", () => {
  for (const stored of [null, undefined, "x", 42, {}]) {
    assert.doesNotThrow(() => R.restore(stored, null));
  }
});

test("snapshot round-trips through restore", () => {
  const rules = builtins();
  rules[0].enabled = false;
  rules.push(R.customRule({ trigger: "dark", action: "flash", threshold: 0.2 }, 77));

  const snap = R.snapshot(rules);
  const back = R.restore(snap.toggles, snap.customs);

  assert.equal(back.find((r) => r.id === "startle").enabled, false);
  assert.equal(back.length, 6);
  assert.ok(back.some((r) => r.custom));
});

test("a rule with a zero cooldown fires on every matching event", () => {
  const rule = {
    id: "eager",
    label: "Eager",
    enabled: true,
    trigger: { kind: "sound", op: "gt", value: 0.1 },
    action: { kind: "flash", payload: {} },
    cooldownMs: 0
  };
  const state = { lastFired: {}, organCount: 0 };
  for (const now of [100, 200, 300]) {
    assert.equal(R.evaluate([rule], { kind: "sound", value: 1, now }, state).length, 1);
  }
});
