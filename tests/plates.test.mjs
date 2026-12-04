/**
 * Organ plate tests — the gate in front of the NERVE plate's button.
 *
 * NERVE hands a URL to the limb, and the limb hands it to the browser. The only
 * thing standing between a typed string and that is `protocol.isUrl`, so it is
 * tested directly rather than through a click handler: a scheme check that only
 * exists inside a DOM listener cannot be tested without a browser, and this one
 * has to hold for messages arriving over the wire as well.
 */
import test from "node:test";
import assert from "node:assert/strict";
import { loadModules, readSource } from "./_load.mjs";

const UC = loadModules(["protocol"]);
const P = UC.protocol;

/* ---------- the NERVE check ---------- */

test("the NERVE check accepts an https address", () => {
  assert.equal(P.isUrl("https://example.com"), true);
});

test("the NERVE check accepts an http address", () => {
  assert.equal(P.isUrl("http://example.com/page?a=1"), true);
});

test("the NERVE check refuses a javascript: address", () => {
  assert.equal(P.isUrl("javascript:alert(1)"), false);
});

test("the NERVE check refuses addresses with no scheme or the wrong one", () => {
  assert.equal(P.isUrl("example.com"), false);
  assert.equal(P.isUrl("data:text/html,<b>x</b>"), false);
  assert.equal(P.isUrl(""), false);
  assert.equal(P.isUrl(null), false);
});

test("the NERVE check refuses whitespace inside an otherwise valid address", () => {
  assert.equal(P.isUrl("https://example.com/a b"), false);
});

/* ---------- the same check guards the wire ---------- */

test("a command:link message carrying javascript: is rejected by validate", () => {
  const msg = {
    v: 1,
    room: "ABCD",
    from: "brain-1",
    to: "*",
    type: "command:link",
    ts: Date.now(),
    payload: { url: "javascript:alert(1)" }
  };
  assert.equal(P.validate(msg).ok, false);
});

test("a command:link message carrying https is accepted by validate", () => {
  const msg = {
    v: 1,
    room: "ABCD",
    from: "brain-1",
    to: "*",
    type: "command:link",
    ts: Date.now(),
    payload: { url: "https://example.com" }
  };
  const result = P.validate(msg);
  assert.equal(result.ok, true, result.reason);
});

/* ---------- the other plates' payloads validate ---------- */

test("the VOICE payload validates", () => {
  const msg = {
    v: 1,
    room: "ABCD",
    from: "brain-1",
    to: "*",
    type: "command:voice",
    ts: Date.now(),
    payload: { kind: "speak", text: "It's alive!" }
  };
  const result = P.validate(msg);
  assert.equal(result.ok, true, result.reason);
});

test("the PING buzz payload validates", () => {
  const msg = {
    v: 1,
    room: "ABCD",
    from: "brain-1",
    to: "*",
    type: "command:pulse",
    ts: Date.now(),
    payload: { pattern: [180, 90, 180, 90, 320] }
  };
  const result = P.validate(msg);
  assert.equal(result.ok, true, result.reason);
});

/* ---------- the Demo Limb's EYE answer ----------
   The demo limb has no camera. If SNAPSHOT did nothing there, the EYE plate would
   look broken to a judge with one tab open, so it answers with a generated test
   card. The card is a pure string, and the same field validator that guards a
   real camera frame guards it too. */

const ORGANS = loadModules(["protocol", "organs"]);

test("the demo test card is an svg data URL naming DEMO EYE", () => {
  const card = ORGANS.organs.Eye.demoCard(1.5);
  assert.equal(typeof card, "string");
  assert.equal(card.indexOf("data:image/svg+xml"), 0);
  assert.equal(decodeURIComponent(card).indexOf("DEMO EYE") !== -1, true);
});

test("the demo test card passes the frame field the protocol checks", () => {
  const card = ORGANS.organs.Eye.demoCard(0);
  assert.equal(ORGANS.protocol.validField("dataUrl", card), true);
});

test("the demo test card is deterministic for one phase", () => {
  assert.equal(ORGANS.organs.Eye.demoCard(2), ORGANS.organs.Eye.demoCard(2));
});

test("a camera-off organ:state note validates on the wire", () => {
  const msg = {
    v: 1,
    room: "ABCD",
    from: "limb-1",
    to: "*",
    type: "organ:state",
    ts: Date.now(),
    payload: { organ: "eye", on: false, note: "camera is off" }
  };
  const result = ORGANS.protocol.validate(msg);
  assert.equal(result.ok, true, result.reason);
});

/* ---------- the limb's answers are wired, not just available ----------
   The plates broke because the switch over the command had no branch. Reading the
   source is a weak test, but it is the only one that catches a branch deleted from
   a DOM-bound handler without a browser. */

test("the limb answers ping, snapshot and link", () => {
  const src = readSource("js/limb.js");
  assert.match(src, /case "command:ping":[\s\S]{0,200}flashPing\(\)/);
  assert.match(src, /case "command:snapshot":[\s\S]{0,80}answerSnapshot\(\)/);
  assert.match(src, /case "command:link":[\s\S]{0,80}showLinkPlate\(/);
});

test("the demo limb speaks and draws its own test card", () => {
  const src = readSource("js/limb.js");
  assert.match(src, /speakDemo/);
  assert.match(src, /demo limb said: /);
  assert.match(src, /Eye\.demoCard/);
});
/* ---------- the organ slots light for every job a limb can do ----------
   The supervisor's probe: with the Demo Limb attached only the `hand` slot lit,
   although every organ plate works. The creature reads `BrainApp.organs()`, so
   that list has to name the capabilities the limb announced, not just the organ
   it was opened as. */

const BRAIN = loadModules(["protocol", "storage", "brain"]);

/** A Brain with no bus and no DOM: enough to hold a registry and answer organs(). */
function fakeBrain() {
  return new BRAIN.BrainApp({ room: "ABCD" });
}

function fakeLimb(id, organ, caps) {
  return {
    id,
    organ,
    caps,
    label: "device",
    transport: "test",
    lastSeen: Date.now(),
    stale: false
  };
}

test("a hand limb with a camera lights hand, eye, link and ping", () => {
  const brain = fakeBrain();
  brain.limbs.set("limb-1", fakeLimb("limb-1", "hand", { eye: true }));

  const organs = brain.organs();
  for (const organ of ["hand", "eye", "link", "ping"]) {
    assert.ok(organs.includes(organ), "organs() must include " + organ + ": " + organs);
  }
});

test("a limb with no camera and no voice still lights link and ping", () => {
  const brain = fakeBrain();
  brain.limbs.set("limb-1", fakeLimb("limb-1", "hand", { eye: false, voice: false }));

  assert.equal(brain.organs().join(","), "hand,link,ping",
    "every limb can be handed a URL and can flash, so those two are universal");
});

test("a speaking limb lights voice too", () => {
  const brain = fakeBrain();
  brain.limbs.set("limb-1", fakeLimb("limb-1", "ear", { voice: true }));

  assert.equal(brain.organs().join(","), "ear,voice,link,ping");
});

test("organs() is de-duplicated and stable in order", () => {
  const brain = fakeBrain();
  brain.limbs.set("a", fakeLimb("a", "hand", { eye: true, voice: true }));
  brain.limbs.set("b", fakeLimb("b", "hand", { eye: true }));

  const organs = brain.organs();
  assert.equal(organs.join(","), "hand,eye,voice,link,ping",
    "two limbs reporting the same capabilities must not repeat a slot");
  assert.equal(brain.organs().join(","), organs.join(","),
    "the same registry must give the same order");
});

test("a stale limb lights nothing", () => {
  const brain = fakeBrain();
  const limb = fakeLimb("limb-1", "hand", { eye: true });
  limb.stale = true;
  brain.limbs.set("limb-1", limb);

  assert.equal(brain.organs().length, 0);
});

test("limbOrgans() reports limbs, not capabilities, so memory stays honest", () => {
  const brain = fakeBrain();
  brain.limbs.set("limb-1", fakeLimb("limb-1", "hand", { eye: true }));

  assert.equal(brain.limbOrgans().join(","), "hand",
    "a remembered assembly must not claim an EYE that no limb was opened as");
  assert.equal(brain.liveLimbCount(), 1,
    "the LIMBS counter counts devices, not lit slots");
});

test("the demo limb reports eye and voice even with no hardware", () => {
  const brain = fakeBrain();
  const caps = brain.limbCaps({
    payload: { organ: "hand", label: "demo", caps: { eye: false, voice: false, clipboard: false } }
  });

  assert.equal(caps.eye, true, "the demo answers SNAPSHOT with its test card");
  assert.equal(caps.voice, true, "the demo answers VOICE with speakDemo");
  assert.equal(caps.clipboard, false, "the reported capabilities are kept, not replaced");

  const real = brain.limbCaps({ payload: { label: "Mac", caps: { eye: true } } });
  assert.equal(JSON.stringify(real), '{"eye":true}',
    "a real limb's probe is reported unchanged");
});
