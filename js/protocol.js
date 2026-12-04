/* ULTIMATE CONNECT — protocol.
   One envelope, one registry of types, one validator. Pure: no DOM, no network,
   no globals beyond the UC namespace. Every inbound message passes through
   validate() before any app code touches it, and validate() never throws. */
(function (global) {
  "use strict";

  var UC = (global.UC = global.UC || {});

  var VERSION = 1;
  var MAX_FILE_BYTES = 50 * 1024 * 1024;
  var CHUNK_BYTES = 16 * 1024;
  var MAX_TEXT = 200000;
  var ROOM_RE = /^[A-Z]{4}$/;
  // Alphabet omits I and O: they are read as 1 and 0 out loud.
  var ROOM_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ";

  /* ---------- ids ---------- */

  var idCounter = 0;

  function randomId(prefix) {
    idCounter = (idCounter + 1) % 1679616;
    var rnd = Math.random().toString(36).slice(2, 8);
    return (prefix ? prefix + "-" : "") + rnd + "-" + idCounter.toString(36);
  }

  function roomCode() {
    var out = "";
    for (var i = 0; i < 4; i++) {
      out += ROOM_ALPHABET.charAt(Math.floor(Math.random() * ROOM_ALPHABET.length));
    }
    return out;
  }

  function normalizeRoom(value) {
    if (typeof value !== "string") return null;
    var room = value.trim().toUpperCase();
    if (!ROOM_RE.test(room)) return null;
    return room;
  }

  /* ---------- envelope ---------- */

  function envelope(room, from, to, type, payload) {
    return {
      v: VERSION,
      id: randomId("m"),
      room: room,
      from: from,
      to: to || "*",
      type: type,
      ts: Date.now(),
      payload: payload || {}
    };
  }

  /* ---------- type registry ---------- */

  var TYPES = {
    "hello": { dir: "limb>brain", payload: { organ: "organ", caps: "caps" } },
    "welcome": { dir: "brain>limb", payload: { limbId: "id", organ: "organ" } },
    "organ:attach": { dir: "both", payload: { organ: "organ" } },
    "organ:detach": { dir: "both", payload: { organ: "organ" } },
    "organ:state": { dir: "limb>brain", payload: { organ: "organ", on: "bool" } },
    "telemetry:frame": { dir: "limb>brain", payload: { jpeg: "dataUrl", brightness: "unit", w: "pos", h: "pos" } },
    "telemetry:mic": { dir: "limb>brain", payload: { level: "unit", peak: "unit" } },
    "telemetry:motion": { dir: "limb>brain", payload: { x: "num", y: "num", tilt: "num", shake: "unit" } },
    "telemetry:vitals": { dir: "limb>brain", payload: { level: "unit", charging: "bool" } },
    "command:clipboard": { dir: "both", payload: { text: "text", receiptId: "id" } },
    "clipboard:receipt": { dir: "both", payload: { receiptId: "id", ok: "bool", mode: "mode" } },
    "command:link": { dir: "both", payload: { url: "url" } },
    "command:voice": { dir: "brain>limb", payload: { kind: "voiceKind" } },
    "command:pulse": { dir: "brain>limb", payload: { pattern: "pattern" } },
    "command:ping": { dir: "brain>limb", payload: {} },
    "command:snapshot": { dir: "brain>limb", payload: {} },
    "file:offer": { dir: "both", payload: { transferId: "id", name: "filename", size: "filesize", chunk: "pos" } },
    "file:accept": { dir: "both", payload: { transferId: "id" } },
    "file:chunk": { dir: "both", payload: { transferId: "id", seq: "index", data: "base64" } },
    "file:done": { dir: "both", payload: { transferId: "id", size: "filesize", chunks: "pos" } },
    "file:cancel": { dir: "both", payload: { transferId: "id" } },
    "file:receipt": { dir: "both", payload: { transferId: "id", ok: "bool", bytes: "index" } },
    "reflex:fire": { dir: "brain>limb", payload: { ruleId: "id", action: "action" } },
    "bye": { dir: "limb>brain", payload: {} }
  };

  var ORGANS = ["hand", "eye", "ear", "arm", "voice", "pulse"];
  var VOICE_KINDS = ["roar", "speak", "tone", "purr"];
  var ACTIONS = ["roar", "arm", "glow", "speak", "pulse", "purr", "flash", "vibrate", "laugh"];
  var MODES = ["auto", "manual", "blocked", "failed"];

  var MAX_SDP = 12000;
  var MAX_URL = 4096;
  var MAX_NAME = 255;
  var MAX_CHUNK_BASE64 = Math.ceil(CHUNK_BYTES / 3) * 4 + 8;

  /* ---------- field validators ----------
     Each returns true/false. They are exported for tests and for the offerers
     to check outgoing values before they leave. */

  function isNum(v) { return typeof v === "number" && isFinite(v); }
  function isUnit(v) { return isNum(v) && v >= 0 && v <= 1; }
  function isPos(v) { return isNum(v) && v >= 0 && v <= 4294967296; }
  function isIndex(v) { return isNum(v) && v >= 0 && Math.floor(v) === v; }
  function isId(v) { return typeof v === "string" && v.length > 0 && v.length <= 80; }
  function isFilename(v) {
    return typeof v === "string" && v.length > 0 && v.length <= MAX_NAME &&
      v.indexOf("\u0000") === -1;
  }
  function isFilesize(v) { return isIndex(v) && v <= MAX_FILE_BYTES; }
  function isBase64(v) {
    return typeof v === "string" && v.length > 0 && v.length <= MAX_CHUNK_BASE64 &&
      /^[A-Za-z0-9+/]+={0,2}$/.test(v);
  }
  function isDataUrl(v) {
    return typeof v === "string" && v.indexOf("data:image/") === 0 && v.length <= 400000;
  }
  function isOrgan(v) { return ORGANS.indexOf(v) !== -1; }
  function isUrl(v) {
    if (typeof v !== "string" || v.length === 0 || v.length > MAX_URL) return false;
    return /^https?:\/\/[^\s]+$/i.test(v);
  }
  function isText(v) { return typeof v === "string" && v.length <= MAX_TEXT; }

  function validField(kind, value) {
    switch (kind) {
      case "num": return isNum(value);
      case "unit": return isUnit(value);
      case "pos": return isPos(value);
      case "index": return isIndex(value);
      case "id": return isId(value);
      case "bool": return typeof value === "boolean";
      case "organ": return isOrgan(value);
      case "filename": return isFilename(value);
      case "filesize": return isFilesize(value);
      case "base64": return isBase64(value);
      case "dataUrl": return isDataUrl(value);
      case "url": return isUrl(value);
      case "text": return isText(value);
      case "mode": return MODES.indexOf(value) !== -1;
      case "action": return ACTIONS.indexOf(value) !== -1;
      case "voiceKind": return VOICE_KINDS.indexOf(value) !== -1;
      case "caps": return isCaps(value);
      case "pattern": return isPattern(value);
      default: return false;
    }
  }

  function isCaps(v) {
    if (!v || typeof v !== "object") return false;
    var keys = Object.keys(v);
    if (keys.length > 16) return false;
    for (var i = 0; i < keys.length; i++) {
      if (typeof v[keys[i]] !== "boolean") return false;
    }
    return true;
  }

  function isPattern(v) {
    if (!Array.isArray(v) || v.length === 0 || v.length > 16) return false;
    for (var i = 0; i < v.length; i++) {
      if (!isPos(v[i]) || v[i] > 5000) return false;
    }
    return true;
  }

  /* ---------- validate ---------- */

  function fail(reason) { return { ok: false, reason: reason }; }

  /**
   * validate(message) -> {ok:true, msg} | {ok:false, reason}
   * Never throws. Extra payload keys are tolerated (forward compatibility);
   * required keys are checked strictly.
   */
  function validate(message) {
    if (!message || typeof message !== "object" || Array.isArray(message)) {
      return fail("not an object");
    }
    if (message.v !== VERSION) return fail("bad version");

    if (typeof message.room !== "string" || !ROOM_RE.test(message.room)) {
      return fail("bad room");
    }
    if (!isId(message.from)) return fail("bad from");
    if (!(message.to === "*" || isId(message.to))) return fail("bad to");
    if (typeof message.type !== "string") return fail("bad type");
    if (!isNum(message.ts)) return fail("bad ts");
    if (message.id !== undefined && !isId(message.id)) return fail("bad id");

    // Own keys only: TYPES is an object literal, so `TYPES["constructor"]` and
    // `TYPES["__proto__"]` resolve to members of Object.prototype and would let an
    // unregistered type through the registry check with no payload rules at all.
    var spec = Object.prototype.hasOwnProperty.call(TYPES, message.type)
      ? TYPES[message.type]
      : null;
    if (!spec) return fail("unknown type " + String(message.type).slice(0, 40));

    var payload = message.payload;
    if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
      return fail("bad payload");
    }

    var fields = spec.payload;
    for (var key in fields) {
      if (!Object.prototype.hasOwnProperty.call(fields, key)) continue;
      if (!Object.prototype.hasOwnProperty.call(payload, key)) {
        return fail("missing payload." + key);
      }
      if (!validField(fields[key], payload[key])) {
        return fail("bad payload." + key);
      }
    }

    if (message.type === "command:voice" && payload.text !== undefined) {
      if (!isText(payload.text)) return fail("bad payload.text");
    }
    if (message.type === "command:link" && !isUrl(payload.url)) {
      return fail("bad payload.url");
    }
    if (message.type === "file:offer" && payload.mime !== undefined) {
      if (typeof payload.mime !== "string" || payload.mime.length > 128) {
        return fail("bad payload.mime");
      }
    }
    if (message.type === "file:chunk" && payload.data.length > MAX_CHUNK_BASE64) {
      return fail("chunk too large");
    }
    if (message.type === "file:done" && payload.size > MAX_FILE_BYTES) {
      return fail("file too large");
    }

    return { ok: true, msg: message };
  }

  /* ---------- chunk arithmetic ---------- */

  function chunkCount(size) {
    if (!isFilesize(size) && size !== 0) return 0;
    return Math.ceil(size / CHUNK_BYTES);
  }

  function chunkSlice(size, seq) {
    var start = seq * CHUNK_BYTES;
    var end = Math.min(start + CHUNK_BYTES, size);
    if (start >= end) return { start: start, end: start };
    return { start: start, end: end };
  }

  /* ---------- export ---------- */

  UC.protocol = {
    VERSION: VERSION,
    MAX_FILE_BYTES: MAX_FILE_BYTES,
    CHUNK_BYTES: CHUNK_BYTES,
    MAX_TEXT: MAX_TEXT,
    ORGANS: ORGANS,
    VOICE_KINDS: VOICE_KINDS,
    ACTIONS: ACTIONS,
    MODES: MODES,
    TYPES: TYPES,
    ROOM_ALPHABET: ROOM_ALPHABET,
    envelope: envelope,
    validate: validate,
    randomId: randomId,
    roomCode: roomCode,
    normalizeRoom: normalizeRoom,
    chunkCount: chunkCount,
    chunkSlice: chunkSlice,
    validField: validField,
    isOrgan: isOrgan,
    isUrl: isUrl,
    isNum: isNum,
    isUnit: isUnit,
    isIndex: isIndex,
    isFilesize: isFilesize
  };
})(typeof globalThis !== "undefined" ? globalThis : this);
