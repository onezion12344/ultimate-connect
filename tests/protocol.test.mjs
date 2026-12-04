/**
 * Protocol tests.
 *
 * The validator is the one piece of code that touches data from outside the page,
 * so it is tested hard: type by type, and against the malformed input a hostile or
 * broken peer would actually send.
 */
import test from "node:test";
import assert from "node:assert/strict";
import { loadModules } from "./_load.mjs";

const UC = loadModules(["protocol"]);
const P = UC.protocol;

/** A valid message of a given type, so each test can mutate one field. */
function sample(type, payload) {
  return P.envelope("ABCD", "limb-1", "*", type, payload);
}

test("envelope has the documented shape", () => {
  const msg = P.envelope("ABCD", "brain-1", "*", "bye", {});
  assert.equal(msg.v, 1);
  assert.equal(msg.room, "ABCD");
  assert.equal(msg.from, "brain-1");
  assert.equal(msg.to, "*");
  assert.equal(msg.type, "bye");
  assert.equal(typeof msg.ts, "number");
  assert.ok(msg.ts > 0);
  assert.deepEqual(msg.payload, {});
});

test("envelope addresses a specific limb", () => {
  const msg = P.envelope("ABCD", "brain-1", "limb-7", "welcome", { limbId: "limb-7", organ: "eye" });
  assert.equal(msg.to, "limb-7");
});

test("room codes are four letters and never contain I or O", () => {
  for (let i = 0; i < 400; i++) {
    const room = P.roomCode();
    assert.match(room, /^[A-Z]{4}$/);
    assert.ok(!room.includes("I"), "room must not contain I: " + room);
    assert.ok(!room.includes("O"), "room must not contain O: " + room);
  }
});

test("normalizeRoom accepts lower case and rejects everything else", () => {
  assert.equal(P.normalizeRoom("abcd"), "ABCD");
  assert.equal(P.normalizeRoom(" ABCD "), "ABCD");
  assert.equal(P.normalizeRoom("ABC"), null);
  assert.equal(P.normalizeRoom("ABCDE"), null);
  assert.equal(P.normalizeRoom("ABC1"), null);
  assert.equal(P.normalizeRoom(""), null);
  assert.equal(P.normalizeRoom(null), null);
  assert.equal(P.normalizeRoom(42), null);
});

/* ---------- acceptance ---------- */

test("a hello from a limb is accepted", () => {
  const msg = sample("hello", {
    organ: "hand",
    caps: { eye: true, ear: false, motion: true, voice: false, vibrate: true, clipboard: true }
  });
  const result = P.validate(msg);
  assert.equal(result.ok, true);
  assert.equal(result.msg.type, "hello");
});

test("a welcome to a limb is accepted", () => {
  const msg = sample("welcome", { limbId: "limb-1", organ: "ear" });
  assert.equal(P.validate(msg).ok, true);
});

test("a clipboard command with text is accepted", () => {
  const msg = sample("command:clipboard", {
    text: "hello from the phone",
    receiptId: "rc-1",
    chars: 20
  });
  assert.equal(P.validate(msg).ok, true);
});

test("a clipboard receipt is accepted in every mode", () => {
  for (const mode of P.MODES) {
    const msg = sample("clipboard:receipt", { receiptId: "rc-1", ok: mode === "auto", mode });
    assert.equal(P.validate(msg).ok, true, "mode " + mode);
  }
});

test("a mic telemetry frame is accepted", () => {
  const msg = sample("telemetry:mic", { level: 0.42, peak: 0.81 });
  assert.equal(P.validate(msg).ok, true);
});

test("a motion telemetry frame is accepted", () => {
  const msg = sample("telemetry:motion", { x: 1.2, y: -3, tilt: 22.5, shake: 0.4 });
  assert.equal(P.validate(msg).ok, true);
});

test("a camera frame with a data URL is accepted", () => {
  const msg = sample("telemetry:frame", {
    jpeg: "data:image/jpeg;base64,AAAA",
    brightness: 0.3,
    w: 480,
    h: 360
  });
  assert.equal(P.validate(msg).ok, true);
});

test("file offer, chunk, done and receipt are accepted", () => {
  const offer = sample("file:offer", {
    transferId: "tf-1",
    name: "photo.jpg",
    size: 1000,
    mime: "image/jpeg",
    chunk: P.CHUNK_BYTES
  });
  assert.equal(P.validate(offer).ok, true);

  const chunk = sample("file:chunk", { transferId: "tf-1", seq: 0, data: "AAAA" });
  assert.equal(P.validate(chunk).ok, true);

  const done = sample("file:done", { transferId: "tf-1", size: 1000, chunks: 1 });
  assert.equal(P.validate(done).ok, true);

  const receipt = sample("file:receipt", { transferId: "tf-1", ok: true, bytes: 1000 });
  assert.equal(P.validate(receipt).ok, true);
});

/* ---------- rejection ---------- */

test("non-objects are rejected without throwing", () => {
  for (const value of [null, undefined, 42, "text", [], true]) {
    const result = P.validate(value);
    assert.equal(result.ok, false, "should reject " + JSON.stringify(value));
    assert.equal(typeof result.reason, "string");
  }
});

test("a wrong version is rejected", () => {
  const msg = sample("bye", {});
  msg.v = 2;
  assert.equal(P.validate(msg).ok, false);
});

test("a bad room is rejected", () => {
  for (const room of ["abc", "ABCDE", "ABC1", "", null, 1234]) {
    const msg = sample("bye", {});
    msg.room = room;
    assert.equal(P.validate(msg).ok, false, "should reject room " + JSON.stringify(room));
  }
});

test("an unknown type is rejected", () => {
  const msg = sample("nonsense:type", {});
  const result = P.validate(msg);
  assert.equal(result.ok, false);
  assert.match(result.reason, /unknown type/);
});

test("a missing payload field is rejected", () => {
  const msg = sample("telemetry:mic", { level: 0.5 });
  const result = P.validate(msg);
  assert.equal(result.ok, false);
  assert.match(result.reason, /payload\.peak/);
});

test("a unit field outside 0..1 is rejected", () => {
  assert.equal(P.validate(sample("telemetry:mic", { level: 1.5, peak: 0.5 })).ok, false);
  assert.equal(P.validate(sample("telemetry:mic", { level: -0.1, peak: 0.5 })).ok, false);
});

test("a non-integer chunk sequence is rejected", () => {
  const msg = sample("file:chunk", { transferId: "tf-1", seq: 1.5, data: "AAAA" });
  assert.equal(P.validate(msg).ok, false);
});

test("a file over the cap is rejected", () => {
  const msg = sample("file:offer", {
    transferId: "tf-1",
    name: "huge.iso",
    size: P.MAX_FILE_BYTES + 1,
    chunk: P.CHUNK_BYTES
  });
  assert.equal(P.validate(msg).ok, false);
});

test("a file at exactly the cap is accepted", () => {
  const msg = sample("file:offer", {
    transferId: "tf-1",
    name: "big.bin",
    size: P.MAX_FILE_BYTES,
    chunk: P.CHUNK_BYTES
  });
  assert.equal(P.validate(msg).ok, true);
});

test("an oversized text payload is rejected", () => {
  const msg = sample("command:clipboard", {
    text: "x".repeat(P.MAX_TEXT + 1),
    receiptId: "rc-1"
  });
  assert.equal(P.validate(msg).ok, false);
});

test("an unknown organ is rejected", () => {
  const msg = sample("organ:attach", { organ: "spleen" });
  assert.equal(P.validate(msg).ok, false);
});

test("a javascript: URL is rejected for command:link", () => {
  for (const url of ["javascript:alert(1)", "data:text/html,<script>", "file:///etc/passwd", ""]) {
    const msg = sample("command:link", { url });
    assert.equal(P.validate(msg).ok, false, "should reject " + url);
  }
});

test("an http URL is accepted for command:link", () => {
  assert.equal(P.validate(sample("command:link", { url: "https://example.com/a?b=1" })).ok, true);
  assert.equal(P.validate(sample("command:link", { url: "http://192.168.1.5:8080" })).ok, true);
});

test("an oversized base64 chunk is rejected", () => {
  const tooBig = "A".repeat(Math.ceil(P.CHUNK_BYTES / 3) * 4 + 64);
  const msg = sample("file:chunk", { transferId: "tf-1", seq: 0, data: tooBig });
  assert.equal(P.validate(msg).ok, false);
});

test("a non-base64 chunk body is rejected", () => {
  const msg = sample("file:chunk", { transferId: "tf-1", seq: 0, data: "not base64 !!" });
  assert.equal(P.validate(msg).ok, false);
});

test("extra payload keys are tolerated for forward compatibility", () => {
  const msg = sample("telemetry:mic", { level: 0.5, peak: 0.5, somethingNew: "ignored" });
  assert.equal(P.validate(msg).ok, true);
});

test("validate never throws on hostile input", () => {
  const hostile = [
    { v: 1 },
    { v: 1, room: "ABCD" },
    { v: 1, room: "ABCD", from: "", to: "*", type: "bye", ts: 1, payload: {} },
    { v: 1, room: "ABCD", from: "a", to: "*", type: "bye", ts: NaN, payload: {} },
    { v: 1, room: "ABCD", from: "a", to: "*", type: "bye", ts: 1, payload: [] },
    { v: 1, room: "ABCD", from: "a", to: {}, type: "bye", ts: 1, payload: {} },
    { v: 1, room: "ABCD", from: "a", to: "*", type: "bye", ts: 1, payload: null }
  ];
  for (const msg of hostile) {
    assert.doesNotThrow(() => P.validate(msg));
    assert.equal(P.validate(msg).ok, false, "should reject " + JSON.stringify(msg));
  }
});

test("a message with a poisoned prototype is handled without pollution", () => {
  // A message parsed from JSON can carry a __proto__ key. validate reads only own
  // properties of the payload, so this must not throw and must not leak anything
  // onto Object.prototype.
  const message = JSON.parse('{"__proto__":{"payload":{"evil":true}},"v":1,' +
    '"room":"ABCD","from":"a","to":"*","type":"bye","ts":1,"payload":{}}');
  assert.doesNotThrow(() => P.validate(message));
  assert.equal({}.evil, undefined, "Object.prototype must not be polluted");
  assert.equal({}.polluted, undefined, "Object.prototype must not be polluted");
});

/* ---------- chunk arithmetic ---------- */

test("chunkCount rounds up", () => {
  assert.equal(P.chunkCount(0), 0);
  assert.equal(P.chunkCount(1), 1);
  assert.equal(P.chunkCount(P.CHUNK_BYTES), 1);
  assert.equal(P.chunkCount(P.CHUNK_BYTES + 1), 2);
  assert.equal(P.chunkCount(P.CHUNK_BYTES * 10), 10);
});

test("chunkSlice covers the file exactly once with no gaps", () => {
  const size = P.CHUNK_BYTES * 2 + 100;
  const total = P.chunkCount(size);
  let covered = 0;
  let previousEnd = 0;
  for (let seq = 0; seq < total; seq++) {
    const slice = P.chunkSlice(size, seq);
    assert.equal(slice.start, previousEnd, "gap before chunk " + seq);
    assert.ok(slice.end > slice.start);
    covered += slice.end - slice.start;
    previousEnd = slice.end;
  }
  assert.equal(covered, size);
  assert.equal(previousEnd, size);
});

test("chunkSlice past the end is empty", () => {
  const slice = P.chunkSlice(10, 5);
  assert.equal(slice.start, slice.end);
});

test("the chunk size leaves room under an SCTP frame", () => {
  // 16 KiB of bytes becomes ~21.9 KB of base64, comfortably under 64 KB.
  const encoded = Math.ceil(P.CHUNK_BYTES / 3) * 4;
  assert.ok(encoded < 64 * 1024, "encoded chunk " + encoded + " must fit an SCTP frame");
});

test("ids are unique and prefixed", () => {
  const seen = new Set();
  for (let i = 0; i < 500; i++) {
    const id = P.randomId("limb");
    assert.ok(id.startsWith("limb-"));
    assert.ok(!seen.has(id), "duplicate id " + id);
    seen.add(id);
  }
});

test("a link failure names the VPN case, and stays short enough to read", () => {
  // Chrome offers ICE candidates only on the default-route interface unless the
  // page holds camera or microphone permission. On a device running a VPN that
  // interface is the tunnel, so two machines on one Wi-Fi never meet. rtc.js
  // exports explain(), so the sentence a person actually sees is reachable here
  // without a browser; the fallback is what an unrecognised failure becomes.
  const RTC = loadModules(["protocol", "rtc"]).rtc;
  const text = RTC.explain("something the table does not know");
  assert.match(text, /same Wi-Fi/);
  assert.match(text, /VPN/);
  // The remedy is now a named control on both pairing plates, so the sentence
  // quotes its label ("ALLOW CAMERA FIRST") rather than describing a gesture.
  assert.match(text, /camera/i, "the alternative to pausing the VPN must be offered");
  assert.match(text, /new offer code/, "the recovery step must be stated");
  assert.ok(text.length < 220, "message is " + text.length + " chars: " + text);
});
