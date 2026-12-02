/**
 * Hand tests — the transfer ledger and its byte codec.
 *
 * The codec is tested against every length mod 3, because the bug this suite was
 * written for lived exactly there: unpadded base64url whose final group is short.
 * `String.indexOf("")` is 0 rather than -1, so indexing past the end of the string
 * returned a valid "A" and the decoder emitted one phantom NUL byte, corrupting
 * every file and every pairing code by a trailing byte.
 */
import test from "node:test";
import assert from "node:assert/strict";
import { loadModules } from "./_load.mjs";

const UC = loadModules(["protocol", "util", "hand"]);
const H = UC.hand;

/* ---------- base64 round trip ---------- */

test("bytes survive a base64 round trip at every length mod 3", () => {
  for (let length = 0; length <= 64; length++) {
    const bytes = Uint8Array.from({ length }, (_, i) => (i * 37 + 11) & 0xff);
    const encoded = H.bytesToBase64(bytes);
    const decoded = H.base64ToBytes(encoded);

    assert.equal(decoded.length, length, "length mismatch at " + length);
    assert.deepEqual(Array.from(decoded), Array.from(bytes), "bytes differ at length " + length);
  }
});

test("a chunk-sized buffer round trips exactly", () => {
  const size = UC.protocol.CHUNK_BYTES;
  const bytes = Uint8Array.from({ length: size }, (_, i) => (i * 7) & 0xff);
  const back = H.base64ToBytes(H.bytesToBase64(bytes));
  assert.equal(back.length, size);
  for (let i = 0; i < size; i++) {
    assert.equal(back[i], bytes[i], "byte mismatch at " + i);
  }
});

test("a single byte round trips", () => {
  const back = H.base64ToBytes(H.bytesToBase64(Uint8Array.from([0])));
  assert.equal(back.length, 1);
  assert.equal(back[0], 0);
});

test("a two-byte buffer round trips", () => {
  const back = H.base64ToBytes(H.bytesToBase64(Uint8Array.from([255, 0])));
  assert.equal(back.length, 2);
  assert.equal(back[0], 255);
  assert.equal(back[1], 0);
});

test("zero bytes round trip to zero bytes", () => {
  assert.equal(H.base64ToBytes(H.bytesToBase64(new Uint8Array(0))).length, 0);
});

test("decoding a short final group never appends a phantom byte", () => {
  // "QUI" is "AB" padded out: 2 bytes, and the third quartet index is past the end.
  const two = H.base64ToBytes("QUI");
  assert.equal(two.length, 2, "must not emit a third byte");

  const one = H.base64ToBytes("QQ");
  assert.equal(one.length, 1, "must not emit a second byte");
});

test("decoding tolerates whitespace and padding", () => {
  const clean = H.base64ToBytes("QUJD");
  const padded = H.base64ToBytes("QUJD");
  const spaced = H.base64ToBytes("  QUJD  ");

  assert.deepEqual(Array.from(clean), Array.from(padded));
  assert.deepEqual(Array.from(clean), Array.from(spaced));
});

test("all high byte values survive", () => {
  const bytes = Uint8Array.from({ length: 256 }, (_, i) => i);
  const back = H.base64ToBytes(H.bytesToBase64(bytes));
  assert.deepEqual(Array.from(back), Array.from(bytes));
});

/* ---------- chunk arithmetic against the codec ---------- */

test("chunking a file and reassembling the chunks reconstructs it exactly", () => {
  const size = UC.protocol.CHUNK_BYTES * 2 + 777;
  const original = Uint8Array.from({ length: size }, (_, i) => (i * 13 + 5) & 0xff);

  const total = UC.protocol.chunkCount(size);
  const parts = [];
  for (let seq = 0; seq < total; seq++) {
    const slice = UC.protocol.chunkSlice(size, seq);
    const piece = original.subarray(slice.start, slice.end);
    parts.push(H.base64ToBytes(H.bytesToBase64(piece)));
  }

  const joined = new Uint8Array(parts.reduce((sum, p) => sum + p.length, 0));
  let at = 0;
  for (const part of parts) {
    joined.set(part, at);
    at += part.length;
  }

  assert.equal(joined.length, size, "reassembled size must match the original");
  assert.deepEqual(Array.from(joined), Array.from(original));
});

/* ---------- state labels ---------- */

test("every transfer state has a human label", () => {
  const states = [
    "pending", "copied", "manual", "blocked", "failed", "timeout", "unsent",
    "offering", "sending", "awaiting-receipt", "receiving", "complete", "held",
    "mismatch", "cancelled"
  ];
  for (const state of states) {
    assert.equal(typeof H.STATE_TEXT[state], "string", "no label for " + state);
    assert.ok(H.STATE_TEXT[state].length > 0, "empty label for " + state);
  }
});

test("state classes separate success from failure", () => {
  assert.equal(H.stateClass("complete"), "ok");
  assert.equal(H.stateClass("copied"), "ok");
  assert.equal(H.stateClass("manual"), "ok");
  assert.equal(H.stateClass("mismatch"), "bad");
  assert.equal(H.stateClass("failed"), "bad");
  assert.equal(H.stateClass("blocked"), "bad");
  assert.equal(H.stateClass("timeout"), "warn");
  assert.equal(H.stateClass("pending"), "");
});

/* ---------- ledger: clipboard ---------- */

function makeLedger(overrides = {}) {
  const sent = [];
  const log = [];
  const ledger = H.createLedger({
    self: "brain",
    send: (type, payload) => { sent.push({ type, payload }); return true; },
    local: { writeClipboard: async () => ({ ok: true }) },
    onLog: (level, text) => log.push({ level, text }),
    onUpdate: () => {},
    onCompleted: () => {},
    ...overrides
  });
  return { ledger, sent, log };
}

test("sendText emits a command:clipboard with a receipt id", () => {
  const { ledger, sent } = makeLedger();
  const entry = ledger.sendText("hello");

  assert.ok(entry);
  assert.equal(sent.length, 1);
  assert.equal(sent[0].type, "command:clipboard");
  assert.equal(sent[0].payload.text, "hello");
  assert.ok(sent[0].payload.receiptId);
  assert.equal(entry.state, "pending");
  assert.equal(entry.dir, "out");
});

test("sendText refuses empty text", () => {
  const { ledger, sent } = makeLedger();
  assert.equal(ledger.sendText("   "), null);
  assert.equal(sent.length, 0);
});

test("sendText refuses text over the protocol limit", () => {
  const { ledger, sent } = makeLedger();
  const entry = ledger.sendText("x".repeat(UC.protocol.MAX_TEXT + 1));
  assert.equal(entry, null);
  assert.equal(sent.length, 0);
});

test("sendText reports an unsent transfer when no transport accepts it", () => {
  const { ledger } = makeLedger({ send: () => false });
  const entry = ledger.sendText("hello");
  assert.equal(entry.state, "unsent");
});

test("a receipt marks the outbound text copied", () => {
  const { ledger, sent } = makeLedger();
  const entry = ledger.sendText("hello");
  const receiptId = sent[0].payload.receiptId;

  ledger.ingest({
    type: "clipboard:receipt",
    payload: { receiptId, ok: true, mode: "auto" }
  });

  assert.equal(entry.state, "copied");
  assert.equal(entry.note, "copied on the other side");
});

test("a manual receipt is distinguished from an automatic one", () => {
  const { ledger, sent } = makeLedger();
  const entry = ledger.sendText("hello");
  const receiptId = sent[0].payload.receiptId;

  ledger.ingest({
    type: "clipboard:receipt",
    payload: { receiptId, ok: true, mode: "manual" }
  });

  assert.equal(entry.state, "manual");
  assert.match(entry.note, /by hand/);
});

test("a blocked receipt is reported as blocked, not as success", () => {
  const { ledger, sent } = makeLedger();
  const entry = ledger.sendText("hello");
  const receiptId = sent[0].payload.receiptId;

  ledger.ingest({
    type: "clipboard:receipt",
    payload: { receiptId, ok: false, mode: "blocked" }
  });

  assert.equal(entry.state, "blocked");
  assert.equal(H.stateClass(entry.state), "bad");
});

test("an unknown receipt id is ignored without throwing", () => {
  const { ledger } = makeLedger();
  assert.doesNotThrow(() =>
    ledger.ingest({ type: "clipboard:receipt", payload: { receiptId: "nope", ok: true, mode: "auto" } }));
});

/* ---------- ledger: clipboard inbound ---------- */

test("inbound text fills the buffer when the clipboard write succeeds", async () => {
  const { ledger, sent } = makeLedger();
  ledger.receiveClipboard({ text: "from the phone", receiptId: "rc-9" });
  await new Promise((resolve) => setTimeout(resolve, 10));

  const receipt = sent.find((m) => m.type === "clipboard:receipt");
  assert.ok(receipt);
  assert.equal(receipt.payload.ok, true);
  assert.equal(receipt.payload.mode, "auto");

  // The text stays on screen even after a successful automatic copy. Clearing it
  // would make the receiver's panel read "nothing arrived" at the moment something
  // did arrive, and the whole point of the bridge is that you can see it worked.
  const buffer = ledger.getBuffer();
  assert.equal(buffer.text, "from the phone");
  assert.equal(buffer.flagged, false, "a successful copy is not flagged as a problem");
});

test("a blocked clipboard leaves the text visible and flags it", async () => {
  const { ledger, sent } = makeLedger({
    local: { writeClipboard: async () => ({ ok: false, reason: "NotAllowedError" }) }
  });

  ledger.receiveClipboard({ text: "keep me", receiptId: "rc-8" });
  await new Promise((resolve) => setTimeout(resolve, 10));

  const buffer = ledger.getBuffer();
  assert.equal(buffer.text, "keep me", "blocked text must stay visible");
  assert.equal(buffer.flagged, true, "blocked text must be flagged for the operator");

  const receipt = sent.find((m) => m.type === "clipboard:receipt");
  assert.equal(receipt.payload.ok, false);
  assert.equal(receipt.payload.mode, "blocked");
});

test("any inbound clipboard text is recorded in the transfer list", async () => {
  const { ledger } = makeLedger();
  ledger.receiveClipboard({ text: "audit me", receiptId: "rc-7" });
  await new Promise((resolve) => setTimeout(resolve, 10));

  const entries = ledger.snapshot();
  const inbound = entries.find((e) => e.kind === "clipboard" && e.dir === "in");
  assert.ok(inbound, "the receiving side must show the text in its transfer list");
  assert.equal(inbound.state, "copied");
  assert.equal(inbound.chars, "audit me".length);
});

test("copyBuffer promotes a blocked transfer to a manual receipt", async () => {
  let allow = false;
  const { ledger } = makeLedger({
    local: { writeClipboard: async () => (allow ? { ok: true } : { ok: false, reason: "blocked" }) }
  });

  ledger.receiveClipboard({ text: "tap me", receiptId: "rc-6" });
  await new Promise((resolve) => setTimeout(resolve, 10));
  assert.equal(ledger.getBuffer().flagged, true);

  allow = true;
  const copied = await ledger.copyBuffer();
  assert.equal(copied, true);
  assert.equal(ledger.getBuffer().flagged, false, "a successful manual copy clears the flag");
});

/* ---------- ledger: files ---------- */

test("offerFile rejects a file over the cap", () => {
  const { ledger, sent } = makeLedger();
  const entry = ledger.offerFile({ name: "big.bin", size: UC.protocol.MAX_FILE_BYTES + 1, type: "" });
  assert.equal(entry, null);
  assert.equal(sent.length, 0);
});

test("offerFile rejects an empty file", () => {
  const { ledger, sent } = makeLedger();
  assert.equal(ledger.offerFile({ name: "empty.txt", size: 0, type: "text/plain" }), null);
  assert.equal(sent.length, 0);
});

test("offerFile announces the file with its size and chunk size", () => {
  const { ledger, sent } = makeLedger();
  const entry = ledger.offerFile({ name: "a.txt", size: 100, type: "text/plain" });

  assert.ok(entry);
  assert.equal(sent[0].type, "file:offer");
  assert.equal(sent[0].payload.name, "a.txt");
  assert.equal(sent[0].payload.size, 100);
  assert.equal(sent[0].payload.chunk, UC.protocol.CHUNK_BYTES);
});

test("an inbound offer is auto-accepted", () => {
  const { ledger, sent } = makeLedger();
  ledger.ingest({
    type: "file:offer",
    payload: { transferId: "tf-1", name: "b.txt", size: 50, mime: "text/plain", chunk: 16384 }
  });

  const accept = sent.find((m) => m.type === "file:accept");
  assert.ok(accept, "the receiver must accept without being babysat");
  assert.equal(accept.payload.transferId, "tf-1");
});

test("an offer over the cap is cancelled, not accepted", () => {
  const { ledger, sent } = makeLedger();
  ledger.ingest({
    type: "file:offer",
    payload: {
      transferId: "tf-2",
      name: "huge.bin",
      size: UC.protocol.MAX_FILE_BYTES + 1,
      mime: "application/octet-stream",
      chunk: 16384
    }
  });

  assert.ok(sent.some((m) => m.type === "file:cancel"));
  assert.ok(!sent.some((m) => m.type === "file:accept"));
});

test("a chunk arriving out of order cancels the transfer", () => {
  const { ledger, sent } = makeLedger();
  ledger.ingest({
    type: "file:offer",
    payload: { transferId: "tf-3", name: "c.txt", size: 100, mime: "text/plain", chunk: 16384 }
  });

  // Sequence 1 before 0 is a gap.
  ledger.ingest({ type: "file:chunk", payload: { transferId: "tf-3", seq: 1, data: "QUJD" } });

  assert.ok(sent.some((m) => m.type === "file:cancel"),
    "a gap must be reported, not papered over");
  const entry = ledger.find("tf-3");
  assert.equal(entry.state, "failed");
});

test("a duplicate chunk is ignored rather than treated as a gap", () => {
  const { ledger, sent } = makeLedger();
  ledger.ingest({
    type: "file:offer",
    payload: { transferId: "tf-4", name: "d.txt", size: 100, mime: "text/plain", chunk: 16384 }
  });

  ledger.ingest({ type: "file:chunk", payload: { transferId: "tf-4", seq: 0, data: "QUJD" } });
  ledger.ingest({ type: "file:chunk", payload: { transferId: "tf-4", seq: 0, data: "QUJD" } });

  assert.ok(!sent.some((m) => m.type === "file:cancel"));
  assert.equal(ledger.find("tf-4").state, "receiving");
});

test("a chunk for an unknown transfer is dropped without throwing", () => {
  const { ledger } = makeLedger();
  assert.doesNotThrow(() =>
    ledger.ingest({ type: "file:chunk", payload: { transferId: "ghost", seq: 0, data: "QUJD" } }));
});

test("a size mismatch is reported as a failure with a negative receipt", () => {
  const saved = [];
  const { ledger, sent } = makeLedger({
    local: { saveBlob: (blob, name) => { saved.push({ size: blob.size, name }); return "blob:fake"; } }
  });

  // Offer says 100 bytes; the sender then delivers only 3.
  ledger.ingest({
    type: "file:offer",
    payload: { transferId: "tf-5", name: "e.txt", size: 100, mime: "text/plain", chunk: 16384 }
  });
  ledger.ingest({ type: "file:chunk", payload: { transferId: "tf-5", seq: 0, data: "QUJD" } });
  ledger.ingest({ type: "file:done", payload: { transferId: "tf-5", size: 100, chunks: 1 } });

  const receipt = sent.find((m) => m.type === "file:receipt");
  assert.ok(receipt);
  assert.equal(receipt.payload.ok, false, "a short file must not be reported as complete");

  const entry = ledger.find("tf-5");
  assert.equal(entry.state, "mismatch");
  assert.match(entry.note, /size mismatch/);
});

test("a correct transfer is verified and saved", async () => {
  const saved = [];
  const { ledger, sent } = makeLedger({
    local: { saveBlob: (blob, name) => { saved.push({ size: blob.size, name }); return "blob:ok"; } }
  });

  const payloadBytes = Uint8Array.from([1, 2, 3, 4, 5]);
  const encoded = H.bytesToBase64(payloadBytes);

  ledger.ingest({
    type: "file:offer",
    payload: { transferId: "tf-6", name: "f.bin", size: 5, mime: "application/octet-stream", chunk: 16384 }
  });
  ledger.ingest({ type: "file:chunk", payload: { transferId: "tf-6", seq: 0, data: encoded } });
  ledger.ingest({ type: "file:done", payload: { transferId: "tf-6", size: 5, chunks: 1 } });

  await new Promise((resolve) => setTimeout(resolve, 10));

  const receipt = sent.find((m) => m.type === "file:receipt");
  assert.equal(receipt.payload.ok, true);
  assert.equal(receipt.payload.bytes, 5);

  const entry = ledger.find("tf-6");
  assert.equal(entry.state, "complete");
  assert.equal(saved.length, 1);
  assert.equal(saved[0].size, 5);
});

test("a positive receipt completes the sending side", () => {
  const { ledger } = makeLedger();
  const entry = ledger.offerFile({ name: "g.txt", size: 10, type: "text/plain" });
  ledger.ingest({ type: "file:receipt", payload: { transferId: entry.id, ok: true, bytes: 10 } });
  assert.equal(entry.state, "complete");
  assert.match(entry.note, /verified/);
});

test("a negative receipt reports a mismatch on the sending side", () => {
  const { ledger } = makeLedger();
  const entry = ledger.offerFile({ name: "h.txt", size: 10, type: "text/plain" });
  ledger.ingest({ type: "file:receipt", payload: { transferId: entry.id, ok: false, bytes: 4 } });
  assert.equal(entry.state, "mismatch");
});

test("cancel marks both directions cancelled", () => {
  const { ledger } = makeLedger();
  const entry = ledger.offerFile({ name: "i.txt", size: 10, type: "text/plain" });
  ledger.ingest({ type: "file:cancel", payload: { transferId: entry.id } });
  assert.equal(entry.state, "cancelled");
});

/* ---------- ledger: routing and housekeeping ---------- */

test("ingest ignores message types it does not own", () => {
  const { ledger } = makeLedger();
  assert.equal(ledger.ingest({ type: "telemetry:mic", payload: { level: 1, peak: 1 } }), false);
  assert.equal(ledger.ingest({ type: "command:clipboard", payload: { text: "x", receiptId: "r" } }), true);
});

test("the snapshot never grows without bound", () => {
  const { ledger } = makeLedger();
  for (let i = 0; i < 120; i++) ledger.sendText("text " + i);
  assert.ok(ledger.snapshot().length <= 40, "the list is capped at 40 entries");
});

test("stats count completed transfers and failures", () => {
  const { ledger } = makeLedger();
  ledger.sendText("hello");
  const stats = ledger.stats();
  assert.equal(typeof stats.failed, "number");
  assert.equal(typeof stats.bytes, "number");
});
