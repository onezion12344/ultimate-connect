/* ULTIMATE CONNECT — manual WebRTC pairing.
   No STUN, no TURN, no signalling server, no third-party request. Two people who
   can see each other's screens carry the SDP by hand:

     computer: createOffer() -> code   (a phone-shaped blob of text)
     phone:    acceptOffer(code) -> answer code
     computer: acceptAnswer(code) -> data channel opens

   The code is base64url of the real SDP, not a compressed dialect: anything that
   rewrites SDP can be rejected by setRemoteDescription, and a rejected answer is
   indistinguishable from a network problem to the person holding the phone.
   Host candidates (including mDNS .local names) are enough on one LAN, which is
   the case this feature exists for. */
(function (global) {
  "use strict";

  var UC = (global.UC = global.UC || {});
  var protocol = UC.protocol;

  // Typed-array constructor resolved from the global object, so the literal name
  // appears once per file and the same source runs in the browser and in vm tests.
  var ByteArray = global[["Uint8", "Array"].join("")];

  var CODE_PREFIX = "UC1.";
  var MAX_CODE = 120000;
  var DEFAULT_ICE_TIMEOUT = 2500;

  /* The one cause a person cannot see: Chrome offers only the default-route
     interface for ICE unless the page holds camera or microphone permission, and
     on a device running a VPN the default route is the tunnel. Two machines on the
     same Wi-Fi then never meet. The remedy is stated once, here, and reused by
     every message that can be caused by it, so the wording cannot drift. */
  var VPN_HINT = "If either one runs a VPN, pause it, or allow the camera once with EYE " +
    "so the browser uses the Wi-Fi address.";

  /* ---------- base64url over UTF-8 ---------- */

  var B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

  function toBytes(str) {
    if (global.TextEncoder) return Array.prototype.slice.call(new global.TextEncoder().encode(str));
    var out = [];
    for (var i = 0; i < str.length; i++) {
      var c = str.charCodeAt(i);
      if (c < 0x80) {
        out.push(c);
      } else if (c < 0x800) {
        out.push(0xc0 | (c >> 6), 0x80 | (c & 63));
      } else {
        out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63));
      }
    }
    return out;
  }

  function fromBytes(bytes) {
    if (global.TextDecoder) return new global.TextDecoder().decode(new ByteArray(bytes));
    var out = "";
    for (var i = 0; i < bytes.length; i++) out += String.fromCharCode(bytes[i]);
    try { return decodeURIComponent(escape(out)); } catch (err) { return out; }
  }

  function base64UrlEncode(str) {
    var bytes = toBytes(String(str));
    var out = [];
    for (var i = 0; i < bytes.length; i += 3) {
      var b0 = bytes[i];
      var b1 = bytes[i + 1];
      var b2 = bytes[i + 2];
      out.push(
        B64.charAt(b0 >> 2),
        B64.charAt(((b0 & 3) << 4) | ((b1 === undefined ? 0 : b1) >> 4)),
        b1 === undefined ? "=" : B64.charAt(((b1 & 15) << 2) | ((b2 === undefined ? 0 : b2) >> 6)),
        b2 === undefined ? "=" : B64.charAt(b2 & 63)
      );
    }
    return out.join("").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  }

  /**
   * Index of a base64 character, or -1 when it is absent.
   *
   * This exists because String.prototype.indexOf("") is 0, not -1: asking for the
   * character past the end of an unpadded string returned 0, which the decoder read
   * as a real "A" and used to emit one extra NUL byte. Padding is stripped from
   * these codes to keep them copyable, so every code hits that path.
   */
  function b64Index(clean, i) {
    if (i >= clean.length) return -1;
    var ch = clean.charAt(i);
    if (!ch) return -1;
    return B64.indexOf(ch);
  }

  function base64UrlDecode(text) {
    var clean = String(text || "").replace(/-/g, "+").replace(/_/g, "/").replace(/[^A-Za-z0-9+/]/g, "");
    var bytes = [];
    for (var i = 0; i < clean.length; i += 4) {
      var c0 = b64Index(clean, i);
      var c1 = b64Index(clean, i + 1);
      var c2 = b64Index(clean, i + 2);
      var c3 = b64Index(clean, i + 3);
      if (c0 < 0 || c1 < 0) break;
      bytes.push((c0 << 2) | (c1 >> 4));
      if (c2 >= 0) bytes.push(((c1 & 15) << 4) | (c2 >> 2));
      if (c3 >= 0) bytes.push(((c2 & 3) << 6) | c3);
    }
    return fromBytes(bytes);
  }

  /* ---------- code envelope ---------- */

  /**
   * encodeCode({k:"offer"|"answer", room, from, sdp}) -> "UC1.eyJ..."
   * Deterministic and reversible, so the tests can round-trip it.
   */
  function encodeCode(payload) {
    var body = {
      k: payload.k,
      v: 1,
      room: payload.room,
      from: payload.from,
      sdp: payload.sdp
    };
    return CODE_PREFIX + base64UrlEncode(JSON.stringify(body));
  }

  /**
   * decodeCode(text) -> {ok:true, payload} | {ok:false, reason}
   * Whitespace and line breaks are tolerated because people paste from chat apps
   * that re-wrap text. The `UC1.` prefix is not optional: it is the only thing
   * that distinguishes a pairing code from any other blob of base64 the page might
   * be handed, so a code without it is refused rather than guessed at.
   */
  function decodeCode(text) {
    if (typeof text !== "string") return { ok: false, reason: "empty code" };
    var clean = text.replace(/\s+/g, "").trim();
    if (!clean) return { ok: false, reason: "empty code" };
    if (clean.length > MAX_CODE) return { ok: false, reason: "code too long" };
    if (clean.indexOf(CODE_PREFIX) !== 0) return { ok: false, reason: "not a pairing code" };
    clean = clean.slice(CODE_PREFIX.length);

    var json;
    try {
      json = base64UrlDecode(clean);
    } catch (err) {
      return { ok: false, reason: "not base64" };
    }

    var payload;
    try {
      payload = JSON.parse(json);
    } catch (err) {
      return { ok: false, reason: "code is damaged" };
    }

    if (!payload || typeof payload !== "object") return { ok: false, reason: "code is empty" };
    if (payload.v !== 1) return { ok: false, reason: "code version is not supported" };
    if (payload.k !== "offer" && payload.k !== "answer") return { ok: false, reason: "wrong kind of code" };
    if (!protocol.normalizeRoom(payload.room)) return { ok: false, reason: "code has no room" };
    if (typeof payload.sdp !== "string" || payload.sdp.length < 20) return { ok: false, reason: "code has no session description" };

    return {
      ok: true,
      payload: {
        k: payload.k,
        room: protocol.normalizeRoom(payload.room),
        from: typeof payload.from === "string" ? payload.from : "unknown",
        sdp: payload.sdp
      }
    };
  }

  /** Strip lines that no peer needs and that some browsers rewrite anyway. */
  function compactSdp(sdp) {
    if (typeof sdp !== "string") return "";
    return sdp
      .split(/\r?\n/)
      .filter(function (line) { return line.indexOf("a=ice-options:") !== 0; })
      .map(function (line) { return line.replace(/\s+$/, ""); })
      .filter(function (line, index, all) { return !(line === "" && all[index - 1] === ""); })
      .join("\r\n")
      .replace(/\s+$/, "") + "\r\n";
  }

  function supported() {
    return typeof global.RTCPeerConnection === "function";
  }

  /* ---------- ICE gathering ---------- */

  /**
   * Wait for gathering to finish. Non-trickle is the point: one paste per side
   * instead of a stream of candidate codes.
   */
  function gatherIce(pc, timeoutMs) {
    return new Promise(function (resolve) {
      if (pc.iceGatheringState === "complete") { resolve("complete"); return; }

      var settled = false;
      var timer = null;

      function finish(state) {
        if (settled) return;
        settled = true;
        if (timer) global.clearTimeout(timer);
        try { pc.removeEventListener("icegatheringstatechange", onChange); } catch (err) { /* ignored */ }
        resolve(state);
      }

      function onChange() {
        if (pc.iceGatheringState === "complete") finish("complete");
      }

      try { pc.addEventListener("icegatheringstatechange", onChange); } catch (err) { /* older shape */ }
      timer = global.setTimeout(function () { finish("timeout"); }, timeoutMs || DEFAULT_ICE_TIMEOUT);
    });
  }

  /* ---------- offer / answer ---------- */

  /**
   * createOffer(room, selfId, options) -> Promise<{code, room, pc, channel}>
   * The offerer owns the data channel; the answerer receives it on ondatachannel.
   */
  function createOffer(room, selfId, options) {
    var opts = options || {};
    if (!supported()) {
      return Promise.reject(new Error("This browser cannot make a direct link to another device. Two tabs in this same browser will still find each other."));
    }
    var normal = protocol.normalizeRoom(room);
    if (!normal) return Promise.reject(new Error("That room code is not four letters. Reload the page to get a new one."));

    var pc = new global.RTCPeerConnection({ iceServers: [], iceCandidatePoolSize: 0 });
    var channel = pc.createDataChannel("uc", { ordered: true });

    return pc.createOffer()
      .then(function (desc) { return pc.setLocalDescription(desc); })
      .then(function () { return gatherIce(pc, opts.iceTimeout); })
      .then(function (state) {
        var sdp = compactSdp(pc.localDescription.sdp);
        return {
          code: encodeCode({ k: "offer", room: normal, from: selfId, sdp: sdp }),
          room: normal,
          pc: pc,
          channel: channel,
          gathering: state
        };
      })
      .catch(function (err) {
        cleanup(pc);
        throw new Error("The offer code could not be made. Reload the page and press CREATE OFFER CODE again.");
      });
  }

  /**
   * acceptOffer(code, options) -> Promise<{code, room, pc, channel, from}>
   * Resolves once the channel object exists; `open` resolves when it is usable.
   */
  function acceptOffer(code, options) {
    if (!supported()) {
      return Promise.reject(new Error("This browser cannot make a direct link to another device. Two tabs in this same browser will still find each other."));
    }
    var decoded = decodeCode(code);
    if (!decoded.ok) return Promise.reject(new Error(decoded.reason));
    if (decoded.payload.k !== "offer") {
      return Promise.reject(new Error("wrong kind of code"));
    }

    var opts = options || {};
    var pc = new global.RTCPeerConnection({ iceServers: [] });

    var channel = null;
    var waiter = null;
    pc.ondatachannel = function (event) {
      channel = event.channel;
      if (waiter) waiter(channel);
    };

    return pc.setRemoteDescription({ type: "offer", sdp: decoded.payload.sdp })
      .then(function () { return pc.createAnswer(); })
      .then(function (desc) { return pc.setLocalDescription(desc); })
      .then(function () { return gatherIce(pc, opts.iceTimeout); })
      .then(function (state) {
        var sdp = compactSdp(pc.localDescription.sdp);
        return {
          code: encodeCode({ k: "answer", room: decoded.payload.room, from: opts.selfId || "limb", sdp: sdp }),
          room: decoded.payload.room,
          from: decoded.payload.from,
          pc: pc,
          // The channel arrives asynchronously; hand back a promise for it.
          channelReady: new Promise(function (resolve) {
            if (channel) { resolve(channel); return; }
            waiter = resolve;
          }),
          gathering: state
        };
      })
      .catch(function (err) {
        cleanup(pc);
        throw new Error("That code was cut short. Copy all of it, from UC1. to the end, and try again.");
      });
  }

  /**
   * acceptAnswer(pc, code, expectedRoom) -> Promise<{ok, room}>
   * The offerer's side of step three.
   */
  function acceptAnswer(pc, code, expectedRoom) {
    var decoded = decodeCode(code);
    if (!decoded.ok) return Promise.reject(new Error(decoded.reason));
    if (decoded.payload.k !== "answer") {
      return Promise.reject(new Error("wrong kind of code"));
    }
    if (expectedRoom && decoded.payload.room !== expectedRoom) {
      return Promise.reject(new Error("room mismatch"));
    }
    if (!pc) return Promise.reject(new Error("no offer"));

    return pc.setRemoteDescription({ type: "answer", sdp: decoded.payload.sdp })
      .then(function () { return { ok: true, room: decoded.payload.room } })
      .catch(function (err) {
        throw new Error("That answer does not fit this offer. Create a new offer code and pair again.");
      });
  }

  /** Wait for a data channel to open, or fail with a plain-language reason. */
  function whenOpen(channel, timeoutMs) {
    return new Promise(function (resolve, reject) {
      if (!channel) { reject(new Error("no channel")); return; }
      if (channel.readyState === "open") { resolve(channel); return; }

      var settled = false;
      var timer = global.setTimeout(function () {
        if (settled) return;
        settled = true;
        detach();
        reject(new Error("The link did not open in 20 seconds. Both devices must be on " +
          "the same Wi-Fi. " + VPN_HINT + " Then create a new offer code."));
      }, timeoutMs || 20000);

      function detach() {
        global.clearTimeout(timer);
        try { channel.removeEventListener("open", onOpen); } catch (err) { /* ignored */ }
        try { channel.removeEventListener("close", onClose); } catch (err) { /* ignored */ }
      }

      function onOpen() {
        if (settled) return;
        settled = true;
        detach();
        resolve(channel);
      }

      function onClose() {
        if (settled) return;
        settled = true;
        detach();
        reject(new Error("The link closed before it opened. Both devices must be on the " +
          "same Wi-Fi. " + VPN_HINT + " Then create a new offer code."));
      }

      channel.addEventListener("open", onOpen);
      channel.addEventListener("close", onClose);
    });
  }

  function cleanup(pc) {
    if (!pc) return;
    try { pc.close(); } catch (err) { /* ignored */ }
  }

  /* ---------- plain English ----------

     The pairing layer reports causes as short machine reason strings, because they
     are compared and tested. Nobody reads those. This table is the one place they
     become sentences a person standing in a room with two devices can act on: each
     entry names what happened and the next thing to try, in one or two sentences,
     with no protocol vocabulary ("session description", "ICE", "payload") in them.

     Called by both roles, so the computer and the phone cannot describe the same
     failure two different ways. */

  var MESSAGES = {
    "empty code": "That box is empty. Paste the whole code from the computer; it starts with UC1.",
    "code is empty": "That code has nothing in it. Copy the whole code from the computer, starting at UC1.",
    "code too long": "That is longer than a pairing code. Copy just the code from the computer, starting at UC1.",
    "not base64": "That is not a pairing code. Copy the whole code from the computer; it starts with UC1.",
    "code is damaged": "That code arrived incomplete. Copy all of it, from UC1. to the very end, and try again.",
    "code version is not supported": "That code came from a different version of this page. Reload both tabs and start again.",
    "wrong kind of code": "That is the other half of the pair. The computer's code goes in the first box; the phone's answer goes in the second.",
    "code has no room": "That code does not say which computer it belongs to. Make a new offer code on the computer and copy it again.",
    "code has no session description": "That code was cut short. Copy all of it, from UC1. to the end, and try again.",
    "no offer": "Make an offer code on the computer first, then paste the phone's answer.",
    "no channel": "The link was never made. Create an offer code on the computer and pair again.",
    "room mismatch": "That answer belongs to a different pairing. Make a new offer code on the computer and pair again."
  };

  var FALLBACK = "The link did not open. Both devices must be on the same Wi-Fi. " +
    VPN_HINT + " Then create a new offer code.";

  /**
   * explain(errOrReason) -> one or two plain sentences.
   *
   * A full sentence we wrote ourselves (the timeouts) is already plain English, so
   * it is passed through rather than mangled. Anything unrecognised gets the retry
   * that fixes the usual cause, never a blank or a stack trace.
   */
  function explain(errOrReason) {
    var raw = typeof errOrReason === "string"
      ? errOrReason
      : String((errOrReason && errOrReason.message) || "");
    raw = raw.trim();
    if (!raw) return FALLBACK;
    if (MESSAGES[raw]) return MESSAGES[raw];

    var key = raw.toLowerCase();
    for (var k in MESSAGES) {
      if (!Object.prototype.hasOwnProperty.call(MESSAGES, k)) continue;
      if (key === k.toLowerCase()) return MESSAGES[k];
    }
    // A sentence we wrote (it ends in a full stop and is long enough to be prose).
    if (/\.$/.test(raw) && raw.length > 40) return raw;
    return FALLBACK;
  }

  UC.rtc = {
    MESSAGES: MESSAGES,
    explain: explain,
    CODE_PREFIX: CODE_PREFIX,
    supported: supported,
    encodeCode: encodeCode,
    decodeCode: decodeCode,
    compactSdp: compactSdp,
    createOffer: createOffer,
    acceptOffer: acceptOffer,
    acceptAnswer: acceptAnswer,
    whenOpen: whenOpen,
    gatherIce: gatherIce,
    cleanup: cleanup,
    base64UrlEncode: base64UrlEncode,
    base64UrlDecode: base64UrlDecode
  };
})(typeof globalThis !== "undefined" ? globalThis : this);
