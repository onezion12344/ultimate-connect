/* ULTIMATE CONNECT — the hand.
   Clipboard text and files, both directions, with receipts. This is the PhoneClip
   core of the product: a phone and a computer that pass text and files without a
   server, an account, or a cloud.

   createLedger() holds every byte of transfer state and knows nothing about the
   DOM. mountUI() renders that state. Both the Brain and the Limb mount the same
   panel, so the two sides are literally the same code.

     var hand = UC.hand.createLedger({
       self: "brain",
       send: fn(type, payload),          // returns true if a transport took it
       local: { writeClipboard: fn, saveBlob: fn, download: fn },
       onLog: fn(level, text),
       onCompleted: fn(entry)
     });
     hand.sendText("hello");
     hand.offerFile(file);
     hand.ingest(msg);                    // every inbound protocol message
     hand.snapshot();                     // [{...}] for rendering */
(function (global) {
  "use strict";

  var UC = (global.UC = global.UC || {});

  // Typed-array constructor, resolved from globalThis so no literal type name is
  // duplicated across files and the module works in both browser and vm tests.
  var ByteArray = global[["Uint8", "Array"].join("")];
  var protocol = UC.protocol;
  var util = UC.util;

  var CHUNK_PAUSE_EVERY = 32;   // chunks between drains
  var RECEIPT_TIMEOUT = 4000;
  var MAX_ENTRIES = 40;

  /* ---------- base64 ---------- */

  var B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

  function bytesToBase64(bytes) {
    var out = [];
    var i;
    for (i = 0; i + 2 < bytes.length; i += 3) {
      var triple = (bytes[i] << 16) | (bytes[i + 1] << 8) | bytes[i + 2];
      out.push(B64[(triple >> 18) & 63], B64[(triple >> 12) & 63],
        B64[(triple >> 6) & 63], B64[triple & 63]);
    }
    var rest = bytes.length - i;
    if (rest === 1) {
      var one = bytes[i] << 16;
      out.push(B64[(one >> 18) & 63], B64[(one >> 12) & 63], "==");
    } else if (rest === 2) {
      var two = (bytes[i] << 16) | (bytes[i + 1] << 8);
      out.push(B64[(two >> 18) & 63], B64[(two >> 12) & 63], B64[(two >> 6) & 63], "=");
    }
    return out.join("");
  }

  /**
   * Same guard as rtc.js: indexOf("") is 0, so a short final group would otherwise
   * decode a phantom trailing byte and corrupt every file by one byte.
   */
  function b64Index(clean, i) {
    if (i >= clean.length) return -1;
    var ch = clean.charAt(i);
    if (!ch) return -1;
    return B64.indexOf(ch);
  }

  function base64ToBytes(text) {
    var clean = String(text || "").replace(/[^A-Za-z0-9+/]/g, "");
    var out = new ByteArray(Math.floor(clean.length * 3 / 4) + 3);
    var p = 0;
    for (var i = 0; i < clean.length; i += 4) {
      var c0 = b64Index(clean, i);
      var c1 = b64Index(clean, i + 1);
      var c2 = b64Index(clean, i + 2);
      var c3 = b64Index(clean, i + 3);
      if (c0 < 0 || c1 < 0) break;
      out[p++] = (c0 << 2) | (c1 >> 4);
      if (c2 >= 0 && p < out.length) out[p++] = ((c1 & 15) << 4) | (c2 >> 2);
      if (c3 >= 0 && p < out.length) out[p++] = ((c2 & 3) << 6) | c3;
    }
    return out.subarray(0, p);
  }

  /* ---------- ledger ---------- */

  function createLedger(options) {
    var opts = options || {};
    var self = opts.self || "node";
    var send = opts.send || function () { return false; };
    var local = opts.local || {};
    var onLog = opts.onLog || function () {};
    var onUpdate = opts.onUpdate || function () {};
    var onCompleted = opts.onCompleted || function () {};

    var entries = [];            // newest first
    var inbound = new Map();     // transferId -> receiving state
    var outbound = new Map();    // transferId -> sending state
    var receipts = new Map();    // receiptId -> entry
    var buffer = { text: "", flagged: false, at: 0 };
    var seq = 0;

    function entryId(prefix) {
      seq++;
      return prefix + "-" + Date.now().toString(36) + "-" + seq.toString(36);
    }

    function push(entry) {
      entries.unshift(entry);
      if (entries.length > MAX_ENTRIES) {
        var dropped = entries.splice(MAX_ENTRIES, entries.length - MAX_ENTRIES);
        dropped.forEach(function (gone) {
          if (gone.revoke) { try { gone.revoke(); } catch (err) { /* ignored */ } }
        });
      }
      onUpdate(entry);
    }

    function find(id) {
      for (var i = 0; i < entries.length; i++) {
        if (entries[i].id === id) return entries[i];
      }
      return null;
    }

    function touch(entry) {
      entry.updated = Date.now();
      onUpdate(entry);
    }

    /* ---------- clipboard out ---------- */

    function sendText(text) {
      var value = String(text == null ? "" : text);
      if (!value.trim()) return null;
      if (value.length > protocol.MAX_TEXT) {
        onLog("warn", "hand: text too long (" + value.length + " chars)");
        return null;
      }

      var receiptId = entryId("rc");
      var id = entryId("tx");
      var entry = {
        id: id,
        dir: "out",
        kind: "clipboard",
        name: util.clip(value, 46),
        chars: value.length,
        state: "pending",
        receiptId: receiptId,
        at: Date.now(),
        updated: Date.now()
      };
      push(entry);
      receipts.set(receiptId, entry);

      var ok = send("command:clipboard", { text: value, receiptId: receiptId, chars: value.length });
      if (!ok) {
        entry.state = "unsent";
        entry.note = "no transport accepted it";
        touch(entry);
        onLog("bad", "hand: no link, text not sent");
        return entry;
      }

      onLog("ok", "hand: sent " + value.length + " chars");
      entry.timer = global.setTimeout(function () {
        if (entry.state !== "pending") return;
        entry.state = "timeout";
        entry.note = "no receipt (other side may be asleep)";
        touch(entry);
        onLog("warn", "hand: clipboard receipt timed out");
      }, RECEIPT_TIMEOUT);

      return entry;
    }

    function onReceipt(payload) {
      var entry = receipts.get(payload.receiptId);
      if (!entry) return;
      if (entry.timer) { global.clearTimeout(entry.timer); entry.timer = null; }

      if (payload.ok) {
        entry.state = payload.mode === "manual" ? "manual" : "copied";
        entry.note = payload.mode === "manual"
          ? "copied by hand on the other side"
          : "copied on the other side";
      } else {
        entry.state = payload.mode === "blocked" ? "blocked" : "failed";
        entry.note = payload.mode === "blocked"
          ? "clipboard blocked there, needs a tap"
          : "the other side could not write it";
      }
      touch(entry);
      onLog(payload.ok ? "ok" : "warn", "hand: receipt " + entry.state + " (" + util.clip(entry.name, 24) + ")");
      onCompleted(entry);
    }

    /* ---------- clipboard in ---------- */

    function receiveClipboard(payload) {
      var text = payload.text;
      var receiptId = payload.receiptId;

      function reply(ok, mode, reason) {
        var out = { receiptId: receiptId, ok: !!ok, mode: mode || "failed" };
        if (reason) out.reason = String(reason).slice(0, 120);
        send("clipboard:receipt", out);
      }

      var writer = local.writeClipboard || function (t) { return util.writeClipboard(t); };

      Promise.resolve().then(function () {
        return writer(text);
      }).then(function (result) {
        var ok = !!(result && result.ok);
        if (ok) {
          // Keep the text visible here too: the spec says it appears on the
          // other side, and a cleared buffer reads as "nothing arrived".
          buffer = { text: text, flagged: false, at: Date.now() };
          push({
            id: entryId("rx"),
            dir: "in",
            kind: "clipboard",
            name: util.clip(text, 46),
            chars: text.length,
            state: "copied",
            at: Date.now(),
            updated: Date.now()
          });
          reply(true, "auto");
          onLog("ok", "hand: clipboard filled (" + text.length + " chars)");
          onUpdate(null);
          return;
        }
        // Blocked: show it, flag it, and make the failure visible instead of silent.
        buffer = { text: text, flagged: true, at: Date.now() };
        reply(false, "blocked", result && result.reason);
        onLog("warn", "hand: clipboard blocked (" + ((result && result.reason) || "policy") + "), tap COPY");
        onUpdate(null);
      }).catch(function (err) {
        buffer = { text: text, flagged: true, at: Date.now() };
        reply(false, "failed", err && err.message);
        onLog("bad", "hand: clipboard write threw");
        onUpdate(null);
      });
    }

    /** The visible COPY button. Promotes a blocked receipt to a manual one. */
    function copyBuffer() {
      var text = buffer.text;
      if (!text) return Promise.resolve(false);
      var writer = local.writeClipboard || function (t) { return util.writeClipboard(t); };
      return Promise.resolve(writer(text)).then(function (result) {
        if (result && result.ok) {
          buffer = { text: text, flagged: false, at: Date.now() };
          onLog("ok", "hand: copied by hand");
          onUpdate(null);
          return true;
        }
        onLog("bad", "hand: still blocked (" + ((result && result.reason) || "?") + ")");
        onUpdate(null);
        return false;
      });
    }

    function getBuffer() {
      return { text: buffer.text, flagged: buffer.flagged, at: buffer.at };
    }

    /* ---------- files out ---------- */

    function offerFile(file) {
      if (!file) return null;
      if (file.size === 0) {
        onLog("bad", "hand: empty file ignored");
        return null;
      }
      if (file.size > protocol.MAX_FILE_BYTES) {
        onLog("bad", "hand: " + util.bytes(file.size) + " exceeds the " +
          util.bytes(protocol.MAX_FILE_BYTES) + " cap");
        return null;
      }

      var transferId = entryId("tf");
      var total = protocol.chunkCount(file.size);
      var entry = {
        id: transferId,
        dir: "out",
        kind: "file",
        name: file.name || "file",
        size: file.size,
        mime: file.type || "application/octet-stream",
        chunks: total,
        sent: 0,
        state: "offering",
        at: Date.now(),
        updated: Date.now()
      };
      push(entry);
      outbound.set(transferId, { entry: entry, file: file, total: total, accepted: false });

      var ok = send("file:offer", {
        transferId: transferId,
        name: entry.name,
        size: file.size,
        mime: entry.mime,
        chunk: protocol.CHUNK_BYTES
      });
      if (!ok) {
        entry.state = "unsent";
        entry.note = "no link";
        touch(entry);
        onLog("bad", "hand: no link, file not offered");
        return entry;
      }
      onLog("ok", "hand: offered " + entry.name + " (" + util.bytes(file.size) + ")");

      entry.timer = global.setTimeout(function () {
        if (entry.state !== "offering") return;
        entry.state = "timeout";
        entry.note = "no answer to the offer";
        touch(entry);
      }, 8000);
      return entry;
    }

    function onAccept(payload) {
      var job = outbound.get(payload.transferId);
      if (!job || job.accepted) return;
      job.accepted = true;
      if (job.entry.timer) { global.clearTimeout(job.entry.timer); job.entry.timer = null; }
      job.entry.state = "sending";
      touch(job.entry);
      pump(job);
    }

    function pump(job) {
      var entry = job.entry;
      var file = job.file;
      var index = 0;
      var cancelled = false;

      job.cancel = function () { cancelled = true; };

      function next() {
        if (cancelled || entry.state === "cancelled") return;
        if (index >= job.total) {
          var done = send("file:done", { transferId: entry.id, size: file.size, chunks: job.total });
          entry.state = done ? "awaiting-receipt" : "unsent";
          if (!done) entry.note = "link dropped at the last chunk";
          touch(entry);
          onLog(done ? "ok" : "bad",
            done ? "hand: sent all " + job.total + " chunks" : "hand: final chunk refused");
          return;
        }

        var slice = protocol.chunkSlice(file.size, index);
        var blob = file.slice(slice.start, slice.end);
        readBlob(blob).then(function (bytes) {
          if (cancelled) return;
          var data = bytesToBase64(bytes);
          var ok = send("file:chunk", {
            transferId: entry.id,
            seq: index,
            data: data
          });
          if (!ok) {
            entry.state = "failed";
            entry.note = "transport refused a chunk";
            touch(entry);
            onLog("bad", "hand: chunk " + index + " refused");
            return;
          }
          index++;
          entry.sent = slice.end;
          if (index % 4 === 0 || index === job.total) touch(entry);

          if (index % CHUNK_PAUSE_EVERY === 0) {
            // Let the transport drain and the browser paint the bar.
            Promise.resolve(typeof job.drain === "function" ? job.drain() : null)
              .then(function () { global.setTimeout(next, 0); });
          } else {
            global.setTimeout(next, 0);
          }
        }).catch(function () {
          entry.state = "failed";
          entry.note = "could not read the file";
          touch(entry);
          onLog("bad", "hand: read failed at chunk " + index);
        });
      }

      next();
    }

    function readBlob(blob) {
      if (typeof blob.arrayBuffer === "function") {
        return blob.arrayBuffer().then(function (buf) { return new ByteArray(buf); });
      }
      return new Promise(function (resolve, reject) {
        var reader = new global.FileReader();
        reader.onload = function () { resolve(new ByteArray(reader.result)); };
        reader.onerror = function () { reject(reader.error || new Error("read error")); };
        reader.readAsArrayBuffer(blob);
      });
    }

    /* ---------- files in ---------- */

    function onOffer(payload) {
      if (payload.size > protocol.MAX_FILE_BYTES) {
        send("file:cancel", { transferId: payload.transferId });
        onLog("bad", "hand: refused " + util.bytes(payload.size) + " (over cap)");
        return;
      }
      if (inbound.has(payload.transferId)) return;

      var total = protocol.chunkCount(payload.size);
      var entry = {
        id: payload.transferId,
        dir: "in",
        kind: "file",
        name: payload.name,
        size: payload.size,
        mime: payload.mime || "application/octet-stream",
        chunks: total,
        received: 0,
        state: "receiving",
        at: Date.now(),
        updated: Date.now()
      };

      inbound.set(payload.transferId, {
        entry: entry,
        parts: new Array(total),
        expected: total,
        next: 0,
        bytes: 0
      });
      push(entry);
      send("file:accept", { transferId: payload.transferId });
      onLog("ok", "hand: receiving " + payload.name + " (" + util.bytes(payload.size) + ")");
    }

    function onChunk(payload) {
      var job = inbound.get(payload.transferId);
      if (!job) {
        onLog("warn", "hand: chunk for unknown transfer dropped");
        return;
      }
      if (payload.seq !== job.next) {
        // Out of order or duplicated: accept a duplicate silently, reject a gap.
        if (payload.seq < job.next) return;
        job.entry.state = "failed";
        job.entry.note = "chunk gap at " + job.next;
        touch(job.entry);
        send("file:cancel", { transferId: payload.transferId });
        onLog("bad", "hand: chunk gap, transfer cancelled");
        inbound.delete(payload.transferId);
        return;
      }

      var bytes = base64ToBytes(payload.data);
      job.parts[payload.seq] = bytes;
      job.next++;
      job.bytes += bytes.length;
      job.entry.received = job.bytes;

      if (job.next % 4 === 0 || job.next === job.expected) touch(job.entry);
    }

    function onDone(payload) {
      var job = inbound.get(payload.transferId);
      if (!job) return;
      inbound.delete(payload.transferId);

      var received = job.parts.filter(Boolean);
      var blob;
      try {
        blob = new global.Blob(received, { type: job.entry.mime });
      } catch (err) {
        job.entry.state = "failed";
        job.entry.note = "could not assemble the file";
        touch(job.entry);
        send("file:receipt", { transferId: payload.transferId, ok: false, bytes: job.bytes });
        onLog("bad", "hand: assembly failed");
        return;
      }

      if (blob.size !== payload.size) {
        job.entry.state = "mismatch";
        job.entry.note = "size mismatch: " + blob.size + " of " + payload.size + " bytes";
        touch(job.entry);
        send("file:receipt", { transferId: payload.transferId, ok: false, bytes: blob.size });
        onLog("bad", "hand: size mismatch " + blob.size + "/" + payload.size);
        return;
      }

      var saved = saveBlob(blob, job.entry);
      job.entry.state = saved ? "complete" : "held";
      job.entry.note = saved
        ? "saved, " + util.bytes(blob.size) + " verified"
        : "verified, use SAVE to keep it";
      touch(job.entry);
      send("file:receipt", { transferId: payload.transferId, ok: true, bytes: blob.size });
      onLog("ok", "hand: " + job.entry.name + " arrived, " + util.bytes(blob.size) + " verified");
      onCompleted(job.entry);
    }

    function saveBlob(blob, entry) {
      var save = local.saveBlob;
      if (save) {
        try {
          var url = save(blob, entry.name);
          if (url) { entry.url = url; entry.revoke = null; }
          return !!url;
        } catch (err) {
          return false;
        }
      }
      if (!global.URL || typeof global.URL.createObjectURL !== "function") return false;
      var objectUrl = global.URL.createObjectURL(blob);
      entry.url = objectUrl;
      entry.revoke = function () { global.URL.revokeObjectURL(objectUrl); };

      var link = global.document.createElement("a");
      link.href = objectUrl;
      link.download = entry.name;
      link.rel = "noopener";
      link.style.display = "none";
      global.document.body.appendChild(link);
      try { link.click(); } finally {
        global.setTimeout(function () {
          if (link.parentNode) link.parentNode.removeChild(link);
        }, 0);
      }
      return true;
    }

    function onFileReceipt(payload) {
      var job = outbound.get(payload.transferId);
      if (!job) return;
      var entry = job.entry;
      if (entry.timer) { global.clearTimeout(entry.timer); entry.timer = null; }

      if (payload.ok) {
        entry.state = "complete";
        entry.note = "size verified there (" + util.bytes(payload.bytes) + ")";
        onLog("ok", "hand: receipt ok for " + entry.name);
      } else {
        entry.state = "mismatch";
        entry.note = "the other side reported a size mismatch";
        onLog("bad", "hand: receipt failed for " + entry.name);
      }
      touch(entry);
      outbound.delete(payload.transferId);
      onCompleted(entry);
    }

    function onCancel(payload) {
      var job = outbound.get(payload.transferId);
      if (job) {
        if (job.cancel) job.cancel();
        job.entry.state = "cancelled";
        job.entry.note = "cancelled by the other side";
        touch(job.entry);
        outbound.delete(payload.transferId);
      }
      var incoming = inbound.get(payload.transferId);
      if (incoming) {
        incoming.entry.state = "cancelled";
        incoming.entry.note = "cancelled by the sender";
        touch(incoming.entry);
        inbound.delete(payload.transferId);
      }
      onLog("warn", "hand: transfer cancelled");
    }

    function cancel(transferId) {
      var job = outbound.get(transferId);
      if (job && job.cancel) job.cancel();
      var entry = find(transferId);
      if (entry && entry.state !== "complete") {
        entry.state = "cancelled";
        entry.note = "cancelled here";
        touch(entry);
      }
      send("file:cancel", { transferId: transferId });
      onLog("warn", "hand: cancelled " + (entry ? util.clip(entry.name, 24) : transferId));
    }

    /* ---------- routing ---------- */

    function ingest(msg) {
      switch (msg.type) {
        case "command:clipboard": receiveClipboard(msg.payload); return true;
        case "clipboard:receipt": onReceipt(msg.payload); return true;
        case "file:offer": onOffer(msg.payload); return true;
        case "file:accept": onAccept(msg.payload); return true;
        case "file:chunk": onChunk(msg.payload); return true;
        case "file:done": onDone(msg.payload); return true;
        case "file:receipt": onFileReceipt(msg.payload); return true;
        case "file:cancel": onCancel(msg.payload); return true;
        default: return false;
      }
    }

    function attachDrain(fn) {
      outbound.forEach(function (job) { job.drain = fn; });
    }

    function snapshot() { return entries.slice(); }

    /** Honest counters for the panel footer and the log line. */
    function stats() {
      var result = { sent: 0, received: 0, failed: 0, bytes: 0 };
      entries.forEach(function (entry) {
        if (entry.state === "failed" || entry.state === "mismatch" || entry.state === "blocked") {
          result.failed++;
        }
        if (entry.kind === "file" && entry.state === "complete") {
          if (entry.dir === "out") result.sent++;
          else result.received++;
          result.bytes += entry.size || 0;
        }
      });
      return result;
    }

    function destroy() {
      receipts.forEach(function (entry) {
        if (entry.timer) global.clearTimeout(entry.timer);
      });
      entries.forEach(function (entry) {
        if (entry.timer) global.clearTimeout(entry.timer);
        if (entry.revoke) { try { entry.revoke(); } catch (err) { /* ignored */ } }
      });
      entries = [];
      inbound.clear();
      outbound.clear();
      receipts.clear();
    }

    return {
      self: self,
      sendText: sendText,
      receiveClipboard: receiveClipboard,
      copyBuffer: copyBuffer,
      getBuffer: getBuffer,
      offerFile: offerFile,
      cancel: cancel,
      ingest: ingest,
      attachDrain: attachDrain,
      snapshot: snapshot,
      stats: stats,
      destroy: destroy,
      find: find
    };
  }

  /* ---------- UI ---------- */

  var STATE_TEXT = {
    pending: "waiting",
    copied: "copied",
    manual: "copied by hand",
    blocked: "blocked",
    failed: "failed",
    timeout: "no receipt",
    unsent: "no link",
    offering: "offering",
    sending: "sending",
    "awaiting-receipt": "verifying",
    receiving: "receiving",
    complete: "complete",
    held: "verified",
    mismatch: "size mismatch",
    cancelled: "cancelled"
  };

  function stateClass(state) {
    if (state === "complete" || state === "copied" || state === "manual" || state === "held") return "ok";
    if (state === "mismatch" || state === "failed" || state === "blocked") return "bad";
    if (state === "timeout" || state === "unsent" || state === "cancelled") return "warn";
    return "";
  }

  /**
   * mountUI(root, ledger, opts) -> { render(), destroy() }
   * opts: { label, acceptDrop }
   */
  function mountUI(root, ledger, options) {
    var opts = options || {};
    var utilRef = util;

    utilRef.clear(root);

    var wrap = utilRef.el("div", "hand-mount");

    /* --- outbound text --- */
    var sendRow = utilRef.el("div", "hand-row");
    var sendLabel = utilRef.el("span", "hand-label", "SEND TEXT");
    var input = utilRef.el("textarea", "hand-input");
    input.rows = 2;
    input.placeholder = "A link, a password, a note.";
    input.setAttribute("aria-label", "Text to send to the other side");
    var sendBtn = utilRef.el("button", "btn btn-wide", "SEND");
    sendBtn.type = "button";
    sendRow.appendChild(sendLabel);
    sendRow.appendChild(input);
    sendRow.appendChild(sendBtn);

    /* --- inbound text --- */
    var inRow = utilRef.el("div", "hand-row");
    var inLabel = utilRef.el("span", "hand-label", "RECEIVED TEXT");
    var bufferNode = utilRef.el("div", "hand-buffer empty", "Nothing received yet.");
    var copyBtn = utilRef.el("button", "btn btn-wide", "COPY");
    copyBtn.type = "button";
    copyBtn.disabled = true;
    inRow.appendChild(inLabel);
    inRow.appendChild(bufferNode);
    inRow.appendChild(copyBtn);

    /* --- files --- */
    var fileRow = utilRef.el("div", "hand-row");
    var fileLabel = utilRef.el("span", "hand-label", "FILES, UP TO " +
      utilRef.bytes(protocol.MAX_FILE_BYTES).toUpperCase());
    var drop = utilRef.el("div", "drop", "DROP A FILE HERE, OR CLICK TO CHOOSE");
    drop.setAttribute("role", "button");
    drop.setAttribute("tabindex", "0");
    var picker = global.document.createElement("input");
    picker.type = "file";
    picker.hidden = true;
    drop.appendChild(picker);
    fileRow.appendChild(fileLabel);
    fileRow.appendChild(drop);

    /* --- receipts --- */
    var listRow = utilRef.el("div", "hand-row");
    var listLabel = utilRef.el("span", "hand-label", "TRANSFERS AND RECEIPTS");
    var list = utilRef.el("ul", "transfers");
    listRow.appendChild(listLabel);
    listRow.appendChild(list);

    wrap.appendChild(sendRow);
    wrap.appendChild(inRow);
    wrap.appendChild(fileRow);
    wrap.appendChild(listRow);
    root.appendChild(wrap);

    function doSend() {
      var text = input.value;
      if (!text.trim()) { input.focus(); return; }
      var entry = ledger.sendText(text);
      if (entry) {
        input.value = "";
        render();
      }
    }

    utilRef.on(sendBtn, "click", doSend);
    utilRef.on(input, "keydown", function (event) {
      if (event.key === "Enter" && (event.metaKey || event.ctrlKey)) {
        event.preventDefault();
        doSend();
      }
    });

    utilRef.on(copyBtn, "click", function () {
      ledger.copyBuffer().then(render);
    });

    function takeFiles(files) {
      if (!files || !files.length) return;
      for (var i = 0; i < files.length; i++) ledger.offerFile(files[i]);
      render();
    }

    utilRef.on(drop, "click", function () { picker.click(); });
    utilRef.on(drop, "keydown", function (event) {
      if (event.key === "Enter" || event.key === " ") {
        event.preventDefault();
        picker.click();
      }
    });
    utilRef.on(picker, "change", function () {
      takeFiles(picker.files);
      picker.value = "";
    });

    ["dragenter", "dragover"].forEach(function (type) {
      utilRef.on(drop, type, function (event) {
        event.preventDefault();
        drop.classList.add("hot");
      });
    });
    ["dragleave", "dragend"].forEach(function (type) {
      utilRef.on(drop, type, function () { drop.classList.remove("hot"); });
    });
    utilRef.on(drop, "drop", function (event) {
      event.preventDefault();
      drop.classList.remove("hot");
      takeFiles(event.dataTransfer && event.dataTransfer.files);
    });

    /* --- render --- */

    function renderRow(entry) {
      var row = utilRef.el("li", "transfer");

      var top = utilRef.el("div", "transfer-top");
      var kind = utilRef.el("span", "transfer-kind",
        (entry.dir === "out" ? "OUT " : "IN ") + (entry.kind === "file" ? "FILE" : "TEXT"));
      var name = utilRef.el("span", "transfer-name", entry.name);
      var state = utilRef.el("span", "transfer-state " + stateClass(entry.state),
        STATE_TEXT[entry.state] || entry.state);
      top.appendChild(kind);
      top.appendChild(name);
      top.appendChild(state);
      row.appendChild(top);

      if (entry.kind === "file") {
        var done = entry.dir === "out" ? entry.sent : entry.received;
        var total = entry.size || 1;
        var track = utilRef.el("div", "bar-track");
        var fill = utilRef.el("div", "bar-fill " + stateClass(entry.state));
        fill.style.width = utilRef.pct(done, total) + "%";
        track.appendChild(fill);
        row.appendChild(track);

        var note = utilRef.el("span", "transfer-note",
          utilRef.bytes(done) + " of " + utilRef.bytes(entry.size));
        row.appendChild(note);

        if (entry.url) {
          var save = utilRef.el("a", "btn btn-ghost btn-wide", "SAVE AGAIN");
          save.href = entry.url;
          save.download = entry.name;
          save.style.textDecoration = "none";
          save.style.textAlign = "center";
          save.style.display = "block";
          save.style.marginTop = "4px";
          row.appendChild(save);
        }
      }

      if (entry.note) {
        row.appendChild(utilRef.el("span", "transfer-note " + stateClass(entry.state), entry.note));
      }

      var stamp = utilRef.el("span", "transfer-note", utilRef.clock(entry.at) + " \u00b7 " + entry.id.slice(-4));
      row.appendChild(stamp);
      return row;
    }

    function render() {
      var buf = ledger.getBuffer();
      if (buf.text) {
        bufferNode.textContent = buf.text;
        bufferNode.classList.remove("empty");
        bufferNode.classList.toggle("flagged", buf.flagged);
        copyBtn.disabled = false;
        copyBtn.textContent = buf.flagged ? "COPY (NEEDS A TAP)" : "COPY";
      } else {
        bufferNode.textContent = "Nothing received yet.";
        bufferNode.classList.add("empty");
        bufferNode.classList.remove("flagged");
        copyBtn.disabled = true;
        copyBtn.textContent = "COPY";
      }

      utilRef.clear(list);
      var entries = ledger.snapshot();
      if (!entries.length) {
        list.appendChild(utilRef.el("li", "hand-empty", "No transfers yet."));
        return;
      }
      // Rendering the whole list keeps progress honest without diffing.
      entries.forEach(function (entry) {
        list.appendChild(renderRow(entry));
      });
    }

    render();

    return {
      render: render,
      destroy: function () {
        utilRef.clear(root);
      }
    };
  }

  UC.hand = {
    createLedger: createLedger,
    mountUI: mountUI,
    bytesToBase64: bytesToBase64,
    base64ToBytes: base64ToBytes,
    STATE_TEXT: STATE_TEXT,
    stateClass: stateClass,
    CHUNK_PAUSE_EVERY: CHUNK_PAUSE_EVERY
  };
})(typeof globalThis !== "undefined" ? globalThis : this);
