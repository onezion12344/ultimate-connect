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
import { loadModules } from "./_load.mjs";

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
