/**
 * Property-based tests for the pairing codec and the message protocol.
 *
 * The example-based tests in `protocol.test.mjs` pin down the cases someone
 * thought of. These check the invariants that must hold for *every* input, which
 * is where the two defects this file was born from lived: a message type inherited
 * from `Object.prototype` passed the registry check, and the codec would decode a
 * bare blob of base64 that carried no `UC1.` marker at all.
 *
 * Inputs are deterministic: every property fixes its seed, so a failure names the
 * seed, the run index and the shrunk input, and `_pbt.mjs` replays it exactly.
 */
import test from "node:test";
import assert from "node:assert/strict";
import { loadModules } from "./_load.mjs";
import {
  forAll,
  int,
  pick,
  bool,
  constant,
  mapOf,
  oneOf,
  unicodeString,
  arrayOf,
  objectOf,
  jsonValue
} from "./_pbt.mjs";

const UC = loadModules(["protocol", "rtc"]);
const P = UC.protocol;
const R = UC.rtc;

const RUNS = 200;

/* ---------- generators ---------- */

/**
 * A codec payload with a valid shape. `from` is arbitrary unicode on purpose:
 * it is the field most likely to be mangled by an encoder that assumes ASCII.
 */
const codecPayload = mapOf(unicodeString(30), (from, rng) => ({
  k: rng() < 0.5 ? "offer" : "answer",
  room: "ABCD",
  from: from,
  sdp: "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\ns=-\r\n" + "x".repeat(20)
}));

/** The same, with arbitrary unicode in the session description too. */
const codecPayloadUnicodeSdp = mapOf(unicodeString(40), (tail) => ({
  k: "offer",
  room: "ABCD",
  from: "limb-1",
  sdp: "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\n" + tail + "y".repeat(20)
}));

/**
 * Generators per payload field kind, keyed by the kind names in `TYPES`.
 * Each one produces only values its validator accepts, so a failure in the
 * round-trip property means the wire mangled a valid message rather than the
 * generator having invented an invalid one.
 */
const kind = {
  num: () => int(-1000, 1000),
  unit: () => mapOf(int(0, 1000), (n) => n / 1000),
  pos: () => int(0, 100000),
  index: () => int(0, 100000),
  // Non-empty by construction: `isId` rejects "".
  id: () => oneOf([constant("limb-1"), constant("m-abc123-1"), mapOf(unicodeString(20), (s) => "x" + s)]),
  bool: () => bool(),
  organ: () => pick(P.ORGANS),
  // No NUL, at least one char: `isFilename` rejects both.
  filename: () => mapOf(unicodeString(12), (s) => "f" + s.replace(/\u0000/g, "")),
  filesize: () => int(0, P.MAX_FILE_BYTES),
  base64: () => constant("QUJDRA=="),
  dataUrl: () => constant("data:image/jpeg;base64,QUJD"),
  url: () => constant("https://example.com/a?b=c"),
  text: () => unicodeString(40),
  mode: () => pick(P.MODES),
  action: () => pick(P.ACTIONS),
  voiceKind: () => pick(P.VOICE_KINDS),
  caps: () => constant({ eye: true, ear: false }),
  // Non-empty, and every entry under the 5000 cap that `isPattern` enforces.
  pattern: () => mapOf(int(1, 5), (n) => [n, n * 2])
};

const TYPE_NAMES = Object.keys(P.TYPES);

const message = mapOf(pick(TYPE_NAMES), (type, rng) => {
  const fields = P.TYPES[type].payload;
  const spec = {};
  for (const key of Object.keys(fields)) spec[key] = kind[fields[key]]();
  return P.envelope("ABCD", "limb-1", "*", type, objectOf(spec)(rng));
});

/* ---------- the codec ---------- */

test("codec round-trips any unicode string", () => {
  forAll("codec round trip", codecPayload, (payload) => {
    const code = R.encodeCode(payload);
    const back = R.decodeCode(code);
    if (!back.ok) throw new Error("decode rejected a code it just encoded: " + back.reason);
    assert.equal(back.payload.k, payload.k);
    assert.equal(back.payload.room, payload.room);
    assert.equal(back.payload.from, payload.from, "the from field did not survive the codec");
    assert.equal(back.payload.sdp, payload.sdp, "the session description did not survive the codec");
  }, { runs: RUNS, seed: 0xc0de });
});

test("codec round-trips arbitrary unicode in the session description", () => {
  forAll("sdp round trip", codecPayloadUnicodeSdp, (payload) => {
    const back = R.decodeCode(R.encodeCode(payload));
    if (!back.ok) throw new Error("decode rejected a code it just encoded: " + back.reason);
    assert.equal(back.payload.sdp, payload.sdp);
  }, { runs: RUNS, seed: 0x5d9 });
});

test("codec rejects any string without the UC1. prefix", () => {
  forAll("no UC1. prefix", unicodeString(48), (text) => {
    // Whitespace is stripped before the prefix is examined, so the property is
    // stated against the form the decoder actually inspects.
    const clean = text.replace(/\s+/g, "").trim();
    if (clean.indexOf(R.CODE_PREFIX) === 0) return;

    const result = R.decodeCode(text);
    if (result.ok) {
      throw new Error("decoded a string that carries no UC1. prefix: " + JSON.stringify(text));
    }
    assert.equal(typeof result.reason, "string");
    assert.ok(result.reason.length > 0, "a rejection must carry a reason");
  }, { runs: RUNS, seed: 0xbadc0de });
});

test("a prefix-less code from encodeCode is refused, not guessed at", () => {
  // The exact case that motivated the property: the body of a real code is valid
  // base64 and used to decode, so any base64 blob the page was handed was treated
  // as a pairing code.
  const code = R.encodeCode({
    k: "offer",
    room: "ABCD",
    from: "limb-1",
    sdp: "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\n"
  });
  assert.equal(R.decodeCode(code).ok, true);
  assert.equal(R.decodeCode(code.slice(R.CODE_PREFIX.length)).ok, false);
});

test("a refused code surfaces as an Error at the public pairing boundary", async () => {
  const rejected = await R.acceptAnswer(null, "not a pairing code").then(
    () => null,
    (error) => error
  );
  assert.ok(rejected instanceof Error, "acceptAnswer must reject with an Error");
  assert.ok(rejected.message.length > 0);
});

test("the encoded length stays within the base64 bound", () => {
  forAll("encoded length bound", codecPayload, (payload) => {
    const code = R.encodeCode(payload);

    const body = JSON.stringify({
      k: payload.k,
      v: 1,
      room: payload.room,
      from: payload.from,
      sdp: payload.sdp
    });
    // Code units, not bytes: the encoder runs the JSON through UTF-8 first, so a
    // lone surrogate occupies three bytes and this is the number that matters.
    const bytes = new TextEncoder().encode(body).length;
    const bound = R.CODE_PREFIX.length + Math.ceil(bytes / 3) * 4;

    if (code.length > bound) {
      throw new Error("code is " + code.length + " chars, bound is " + bound);
    }
    assert.ok(code.indexOf(R.CODE_PREFIX) === 0, "a code always starts with the prefix");
    // base64url alphabet only after the prefix: no "+", "/" or "=" survives.
    assert.match(code, /^UC1\.[A-Za-z0-9_-]+$/);
  }, { runs: RUNS, seed: 0x1e4 });
});

/* ---------- the protocol ---------- */

test("validation never throws on an arbitrary JSON-like value", () => {
  forAll("validate never throws", jsonValue(3), (value) => {
    // Both entry points are reached at runtime, and neither may throw: inbound
    // data is untrusted, so a malformed message is dropped and counted.
    const result = P.validate(value);
    assert.equal(typeof result, "object");
    assert.equal(typeof result.ok, "boolean");
    if (!result.ok) assert.equal(typeof result.reason, "string");
  }, { runs: RUNS, seed: 0xbeef });
});

test("a valid message survives serialise -> parse -> validate unchanged", () => {
  forAll("wire round trip", message, (original) => {
    const wire = JSON.stringify(original);
    const parsed = JSON.parse(wire);
    const result = P.validate(parsed);

    if (!result.ok) {
      throw new Error("a valid " + original.type + " was rejected: " + result.reason);
    }
    assert.deepEqual(result.msg, parsed, "validate must hand back the message it was given");
    assert.equal(JSON.stringify(result.msg), wire, "the wire form must be stable");
  }, { runs: RUNS, seed: 0x5a1e });
});

test("the type registry rejects names it inherits from Object.prototype", () => {
  // The defect this guards: `TYPES[message.type]` resolved `constructor`,
  // `toString`, `valueOf` and the rest to members of Object.prototype. Those
  // objects have no `payload` map, so such a message passed with no per-field
  // checks at all and reached a `switch` that had no case for it.
  const forged = ["__proto__", "constructor", "toString", "valueOf", "hasOwnProperty",
    "isPrototypeOf", "propertyIsEnumerable", "toLocaleString"];

  for (const type of forged) {
    const result = P.validate(P.envelope("ABCD", "brain-1", "*", type, {}));
    assert.equal(result.ok, false, "forged type " + type + " was accepted");
    assert.match(result.reason, /unknown type/);
  }
});

test("command:link refuses javascript:, data: and file: URLs", () => {
  assert.equal(P.validate(P.envelope("ABCD", "b", "*", "command:link",
    { url: "https://example.com/ok" })).ok, true);

  forAll("bad url scheme", mapOf(unicodeString(24), (tail) => tail), (tail) => {
    for (const scheme of ["javascript:", "data:", "file:"]) {
      const url = scheme + tail;
      const result = P.validate(P.envelope("ABCD", "brain-1", "*", "command:link", { url }));
      if (result.ok) {
        throw new Error("accepted " + JSON.stringify(url) + " on command:link");
      }
    }
  }, { runs: RUNS, seed: 0x11 });

  // Casing is not a way around it: the scheme check is case-insensitive.
  for (const url of ["JaVaScRiPt:alert(1)", "DATA:text/html,<script>", "File:///etc/passwd"]) {
    assert.equal(P.validate(P.envelope("ABCD", "b", "*", "command:link", { url })).ok, false);
  }
});

test("normalizeRoom is idempotent", () => {
  const roomish = oneOf([unicodeString(10), constant("abcd"), constant(" ABCD "), constant("A1CD")]);

  forAll("normalizeRoom idempotent", roomish, (value) => {
    const once = P.normalizeRoom(value);
    const twice = P.normalizeRoom(once);
    if (once !== twice) {
      throw new Error("normalizeRoom(" + JSON.stringify(once) + ") is " +
        JSON.stringify(twice) + ", not itself");
    }
    if (once !== null) assert.match(once, /^[A-Z]{4}$/);
  }, { runs: RUNS, seed: 0x2 });
});

test("a normalised room is always accepted by the envelope validator", () => {
  const roomish = oneOf([constant("abcd"), constant(" ABCD "), constant("WXYZ")]);

  forAll("room accepted", roomish, (value) => {
    const room = P.normalizeRoom(value);
    if (!room) return;
    const result = P.validate(P.envelope(room, "brain-1", "*", "bye", {}));
    assert.equal(result.ok, true, "envelope rejected a normalised room " + room + ": " + result.reason);
  }, { runs: RUNS, seed: 0x3 });
});

/* ---------- the harness itself ---------- */

test("forAll reports the seed, the run and the shrunk input", () => {
  // A property tester that cannot reproduce a failure is a random test. This
  // pins the failure message, because it is what the next reader works from.
  let reported = null;
  try {
    forAll("always fails past twenty", mapOf(int(0, 40), (n, rng) => {
      return { n: n, label: "abcdefghij".slice(0, 1 + Math.floor(rng() * 10)) };
    }), (input) => {
      if (input.n > 20) throw new Error("too big: " + input.n);
    }, { runs: 100, seed: 4 });
  } catch (error) {
    reported = error;
  }

  assert.ok(reported instanceof Error, "a failing property must throw an Error");
  assert.match(reported.message, /property failed: always fails past twenty/);
  assert.match(reported.message, /seed 4, run \d+ of 100/);
  assert.match(reported.message, /failing input: /);
  assert.match(reported.message, /reason: too big: /);
  assert.match(reported.message, /reproduce: the same seed with runs: \d+/);
});
