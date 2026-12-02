/* ULTIMATE CONNECT — transports.
   A transport is anything that can carry an envelope:
     { name, start(), stop(), send(msg) -> bool|Promise, drain() -> Promise, ready() }

   Three implementations:
     BroadcastTransport  same-browser tabs, BroadcastChannel
     LoopbackTransport   in-process pair, used by the Demo Limb, async on purpose
     WebRTCTransport     cross-device, wraps an RTCDataChannel

   The Bus holds a list of transports and de-duplicates messages that arrive twice
   (two tabs in one browser can be reachable over both BroadcastChannel and WebRTC). */
(function (global) {
  "use strict";

  var UC = (global.UC = global.UC || {});
  var protocol = UC.protocol;

  var CHANNEL_PREFIX = "ultimate-connect:";
  var DUPE_WINDOW = 4000;

  /* ================= BroadcastChannel ================= */

  function BroadcastTransport(room, opts) {
    this.name = "tab";
    this.room = room;
    this.channel = null;
    this.sink = null;
    this.opts = opts || {};
  }

  BroadcastTransport.supported = function () {
    return typeof global.BroadcastChannel === "function";
  };

  BroadcastTransport.prototype.start = function (sink) {
    if (!BroadcastTransport.supported()) {
      throw new Error("BroadcastChannel is not available");
    }
    this.sink = sink;
    this.channel = new global.BroadcastChannel(CHANNEL_PREFIX + this.room);
    var self = this;
    this.channel.onmessage = function (event) {
      if (self.sink) self.sink(event.data, self);
    };
    // A channel cannot be resumed after close, so a room change rebuilds the transport.
    this.channel.onmessageerror = function () {
      if (self.opts.onError) self.opts.onError(new Error("channel message error"));
    };
    return this;
  };

  BroadcastTransport.prototype.stop = function () {
    if (this.channel) {
      try { this.channel.close(); } catch (err) { /* already closed */ }
      this.channel = null;
    }
    this.sink = null;
  };

  BroadcastTransport.prototype.send = function (message) {
    if (!this.channel) return false;
    try {
      this.channel.postMessage(message);
      return true;
    } catch (err) {
      if (this.opts.onError) this.opts.onError(err);
      return false;
    }
  };

  BroadcastTransport.prototype.drain = function () {
    return Promise.resolve();
  };

  BroadcastTransport.prototype.ready = function () { return true; };

  /* ================= Loopback ================= */

  function LoopbackTransport(label, opts) {
    this.name = "loop";
    this.label = label || "loopback";
    this.peer = null;
    this.sink = null;
    this.opts = opts || {};
    this.latency = typeof opts?.latency === "number" ? opts.latency : 8;
  }

  LoopbackTransport.prototype.start = function (sink) {
    this.sink = sink;
    return this;
  };

  LoopbackTransport.prototype.stop = function () {
    this.sink = null;
    this.peer = null;
  };

  LoopbackTransport.prototype.send = function (message) {
    var self = this;
    var peer = this.peer;
    if (!peer || !peer.sink) return false;
    // Async and copied, so the loopback behaves like a real wire: the sender
    // never observes the receiver's side effects inside its own send() call.
    var copy = JSON.parse(JSON.stringify(message));
    global.setTimeout(function () {
      if (peer.sink) peer.sink(copy, peer);
      if (self.opts.onDelivered) self.opts.onDelivered(copy);
    }, this.latency);
    return true;
  };

  LoopbackTransport.prototype.drain = function () {
    var ms = this.latency + 2;
    return new Promise(function (resolve) { global.setTimeout(resolve, ms); });
  };

  LoopbackTransport.prototype.ready = function () { return true; };

  /** Wire two loopback transports into each other. */
  function loopPair(latency) {
    var a = new LoopbackTransport("loop-a", { latency: latency });
    var b = new LoopbackTransport("loop-b", { latency: latency });
    a.peer = b;
    b.peer = a;
    return [a, b];
  }

  /* ================= WebRTC data channel ================= */

  function WebRTCTransport(channel, opts) {
    this.name = "rtc";
    this.channel = channel;
    this.sink = null;
    this.opts = opts || {};
    this.bufferedLow = 65536;
    this._waiter = null;
    this._closed = false;

    var self = this;
    this._onMessage = function (event) {
      var data = event.data;
      if (typeof data !== "string") {
        if (self.opts.onError) self.opts.onError(new Error("non-text frame ignored"));
        return;
      }
      var parsed;
      try {
        parsed = JSON.parse(data);
      } catch (err) {
        if (self.opts.onError) self.opts.onError(new Error("malformed frame ignored"));
        return;
      }
      if (self.sink) self.sink(parsed, self);
    };

    this._onClose = function () {
      self._closed = true;
      self._release();
      if (self.opts.onClose) self.opts.onClose();
    };

    this._onOpen = function () {
      self._closed = false;
      if (channel.bufferedAmountLowThreshold !== undefined) {
        channel.bufferedAmountLowThreshold = self.bufferedLow;
      }
    };

    this._onLow = function () { self._release(); };

    channel.addEventListener("message", this._onMessage);
    channel.addEventListener("close", this._onClose);
    channel.addEventListener("open", this._onOpen);
    channel.addEventListener("bufferedamountlow", this._onLow);
  }

  WebRTCTransport.prototype.start = function (sink) {
    this.sink = sink;
    return this;
  };

  WebRTCTransport.prototype.stop = function () {
    this._closed = true;
    this._release();
    var channel = this.channel;
    if (!channel) return;
    try {
      channel.removeEventListener("message", this._onMessage);
      channel.removeEventListener("close", this._onClose);
      channel.removeEventListener("open", this._onOpen);
      channel.removeEventListener("bufferedamountlow", this._onLow);
      channel.close();
    } catch (err) { /* already gone */ }
    this.sink = null;
    this.channel = null;
  };

  WebRTCTransport.prototype.ready = function () {
    return !!this.channel && this.channel.readyState === "open" && !this._closed;
  };

  WebRTCTransport.prototype.send = function (message) {
    if (!this.ready()) return false;
    try {
      this.channel.send(JSON.stringify(message));
      return true;
    } catch (err) {
      if (this.opts.onError) this.opts.onError(err);
      return false;
    }
  };

  WebRTCTransport.prototype.drain = function () {
    var self = this;
    if (!this.ready()) return Promise.resolve();
    if (this.channel.bufferedAmount <= this.bufferedLow) return Promise.resolve();

    return new Promise(function (resolve) {
      var settled = false;
      var finish = function () {
        if (settled) return;
        settled = true;
        self._waiter = null;
        resolve();
      };
      self._waiter = finish;
      // A stalled receiver must not hang the pump forever.
      global.setTimeout(finish, 2000);
    });
  };

  WebRTCTransport.prototype._release = function () {
    if (this._waiter) this._waiter();
  };

  /* ================= Bus ================= */

  function Bus(options) {
    var opts = options || {};
    this.room = protocol.normalizeRoom(opts.room) || "AAAA";
    this.selfId = opts.selfId || protocol.randomId(opts.role || "node");
    this.role = opts.role || "node";
    this.transports = [];
    this.listeners = [];
    this.seen = new Map();
    this.rejected = 0;
    this.sent = 0;
    this.beforeSend = opts.beforeSend || null;
  }

  Bus.prototype.add = function (transport) {
    var self = this;
    this.transports.push(transport);
    transport.start(function (raw, t) { self.receive(raw, t); });
    return transport;
  };

  Bus.prototype.remove = function (transport) {
    var index = this.transports.indexOf(transport);
    if (index === -1) return false;
    this.transports.splice(index, 1);
    try { transport.stop(); } catch (err) { /* ignored */ }
    return true;
  };

  Bus.prototype.bye = function () {
    this.transports.slice().forEach(function (t) {
      try { t.stop(); } catch (err) { /* ignored */ }
    });
    this.transports = [];
  };

  Bus.prototype.setRoom = function (room) {
    var next = protocol.normalizeRoom(room);
    if (!next || next === this.room) return false;
    this.room = next;
    this.seen.clear();
    return true;
  };

  Bus.prototype.onMessage = function (fn) {
    this.listeners.push(fn);
    var listeners = this.listeners;
    return function () {
      var i = listeners.indexOf(fn);
      if (i !== -1) listeners.splice(i, 1);
    };
  };

  /** Build an envelope, stamping the bus room and self id. */
  Bus.prototype.message = function (type, payload, to) {
    return protocol.envelope(this.room, this.selfId, to || "*", type, payload);
  };

  /** Send already-built envelope(s). Returns true when at least one transport took it. */
  Bus.prototype.send = function (message) {
    if (!message || message.room !== this.room) return false;
    var msg = message;
    msg.from = msg.from || this.selfId;
    if (this.beforeSend) msg = this.beforeSend(msg) || msg;

    var delivered = false;
    for (var i = 0; i < this.transports.length; i++) {
      var t = this.transports[i];
      var ok = false;
      try { ok = t.send(msg); } catch (err) { ok = false; }
      if (ok) delivered = true;
    }
    if (delivered) {
      this.sent++;
      this._markLocal(msg);
    }
    return delivered;
  };

  /** send(type, payload, to) shorthand. */
  Bus.prototype.emit = function (type, payload, to) {
    return this.send(this.message(type, payload, to));
  };

  Bus.prototype.receive = function (raw, transport) {
    if (!raw || typeof raw !== "object") { this.rejected++; return; }
    if (raw.from === this.selfId) return;

    var check = protocol.validate(raw);
    if (!check.ok) {
      this.rejected++;
      this._notifyInvalid(raw, check.reason, transport);
      return;
    }
    if (raw.room !== this.room) return;

    if (raw.id) {
      if (this.seen.has(raw.id)) return;
      this.seen.set(raw.id, Date.now());
      this._evict();
    }

    var msg = raw;
    for (var i = 0; i < this.listeners.length; i++) {
      try {
        this.listeners[i](msg, transport);
      } catch (err) {
        // One broken subscriber must not stop the rest.
        if (global.console) global.console.error("[uc] listener failed", err);
      }
    }
  };

  Bus.prototype._notifyInvalid = function (raw, reason, transport) {
    for (var i = 0; i < this.listeners.length; i++) {
      var fn = this.listeners[i];
      if (fn && fn.invalid) {
        try { fn.invalid(raw, reason, transport); } catch (err) { /* ignored */ }
      }
    }
    if (global.console && this.rejected <= 12) {
      global.console.warn("[uc] dropped message:", reason);
    }
  };

  Bus.prototype._markLocal = function (msg) {
    if (!msg.id) return;
    this.seen.set(msg.id, Date.now());
  };

  Bus.prototype._evict = function () {
    if (this.seen.size < 512) return;
    var cutoff = Date.now() - DUPE_WINDOW * 2;
    var self = this;
    this.seen.forEach(function (ts, id) {
      if (ts < cutoff) self.seen.delete(id);
    });
  };

  /** Wait for every transport buffer to fall below its low-water mark. */
  Bus.prototype.drain = function () {
    var waits = this.transports.map(function (t) {
      try { return t.drain(); } catch (err) { return Promise.resolve(); }
    });
    return Promise.all(waits);
  };

  /** Yield to the event loop; lets the browser paint the progress bar. */
  Bus.prototype.yield = function () {
    return new Promise(function (resolve) {
      if (global.requestAnimationFrame) global.requestAnimationFrame(function () { resolve(); });
      else global.setTimeout(resolve, 0);
    });
  };

  Bus.prototype.status = function () {
    var live = 0;
    for (var i = 0; i < this.transports.length; i++) {
      if (this.transports[i].ready()) live++;
    }
    return {
      room: this.room,
      selfId: this.selfId,
      role: this.role,
      transports: this.transports.length,
      live: live,
      sent: this.sent,
      rejected: this.rejected
    };
  };

  Bus.prototype.names = function () {
    return this.transports.map(function (t) { return t.name; });
  };

  UC.transport = {
    Bus: Bus,
    BroadcastTransport: BroadcastTransport,
    LoopbackTransport: LoopbackTransport,
    WebRTCTransport: WebRTCTransport,
    loopPair: loopPair,
    CHANNEL_PREFIX: CHANNEL_PREFIX
  };
})(typeof globalThis !== "undefined" ? globalThis : this);
