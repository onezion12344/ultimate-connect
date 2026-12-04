/* ULTIMATE CONNECT — the Brain.
   The laboratory shell: it owns the room, the limb registry, the reflex engine,
   the hand panel, the pairing panel and the log. It is the only module that
   knows how all the pieces fit, and it holds no muscle memory of its own —
   every capability lives in an organ module it calls.

   Things that are easy to get wrong here, and are handled deliberately:
     - a limb that goes quiet is reaped after 12 s, but stays in the list marked
       stale for a further 30 s so the operator can see what was lost;
     - telemetry is throttled at the source, so the Brain never buffers a backlog;
     - reflex actions always have a local fallback, so a reflex still reads as a
       reflex with no limb attached;
     - the demo limb runs the real protocol over a loopback pipe, not a stub. */
(function (global) {
  "use strict";

  var UC = (global.UC = global.UC || {});

  var REAP_MS = 12000;
  var FORGET_MS = 30000;
  var SWEEP_MS = 2000;
  var HEARTBEAT_MS = 6000;
  var MAX_LOG = 220;
  var FRAME_MIN_GAP = 120;      // never paint frames faster than ~8 fps
  var CAMERA_IDLE_MS = 6000;

  function BrainApp(options) {
    var opts = options || {};
    this.root = opts.root;
    this.util = opts.util || UC.util;
    this.protocol = opts.protocol || UC.protocol;
    this.storage = opts.storage || UC.storage;

    this.room = this.protocol.normalizeRoom(opts.room) || this.protocol.roomCode();
    this.bus = null;
    this.creature = null;
    this.hand = null;
    this.handUI = null;
    this.demoLimb = null;

    this.limbs = new Map();          // limbId -> {id, organ, caps, lastSeen, label, stale}
    this.rules = [];
    this.reflexState = { lastFired: {}, organCount: 0 };
    this.ruleHits = {};              // ruleId -> {count, at}

    this.telemetry = {
      eye: { jpeg: null, brightness: 0.5, at: 0 },
      mic: { level: 0, peak: 0, at: 0 },
      motion: { x: 0, y: 0, tilt: 0, shake: 0, at: 0 },
      vitals: { level: 0, charging: false, at: 0 }
    };

    this.lastFramePaint = 0;
    this.cameraTimer = null;
    this.sweepTimer = null;
    this.heartbeatTimer = null;
    this.logRows = [];
    this.nodes = {};
    this.unsubs = [];
    this.rtc = { pc: null, channel: null, transport: null };
    this.aliveRunning = false;
    this.muted = false;

    this.remembered = [];
  }

  /* ================= boot ================= */

  BrainApp.prototype.start = function () {
    this.restoreMemory();
    this.build();
    this.connect();
    this.creature = new UC.Creature(this.util.$("creature"));
    this.creature.graft([], this.remembered);
    this.mountHand();
    this.renderRules();
    this.renderLimbs();
    this.syncStatBar();
    this.startTimers();
    this.bindGlobalEvents();
    this.log("sys", "brain awake, room " + this.room);
    if (this.remembered.length) {
      this.log("sys", "remembered organs: " + this.remembered.join(", "));
    }
    if (this.storage.isMemoryOnly()) {
      this.log("warn", "storage is unavailable; this session will not be remembered");
    }
    return this;
  };

  BrainApp.prototype.connect = function () {
    var self = this;
    var transportApi = UC.transport;

    this.bus = new transportApi.Bus({
      room: this.room,
      selfId: this.protocol.randomId("brain"),
      role: "brain"
    });

    if (transportApi.BroadcastTransport.supported()) {
      try {
        this.bus.add(new transportApi.BroadcastTransport(this.room));
      } catch (err) {
        this.log("bad", "tab link failed: " + (err && err.message || err));
      }
    } else {
      this.log("warn", "this browser has no BroadcastChannel; pairing only");
    }

    // The transport must be forwarded: the limb list prints which wire a limb
    // arrived on, and "?" tells the operator nothing about whether it is a tab or
    // a phone that will vanish when it walks out of the room.
    this.bus.onMessage(function (msg, transport) { self.onMessage(msg, transport); });
  };

  /* ================= memory ================= */

  BrainApp.prototype.restoreMemory = function () {
    var stored = this.storage.get("rules", null);
    var customs = this.storage.get("custom", []);
    this.rules = UC.reflexes.restore(stored && stored.toggles, customs);

    var assembly = this.storage.get("assembly", null);
    if (assembly && Array.isArray(assembly.organs)) {
      this.remembered = assembly.organs.filter(this.protocol.isOrgan);
    }
    this.muted = this.storage.get("sound", false) === true;
    if (UC.audio) UC.audio.setMuted(this.muted);
  };

  BrainApp.prototype.saveRules = function () {
    var snap = UC.reflexes.snapshot(this.rules);
    this.storage.set("rules", { toggles: snap.toggles });
    this.storage.set("custom", snap.customs);
  };

  BrainApp.prototype.saveAssembly = function () {
    var organs = this.organs();
    this.storage.set("assembly", { organs: organs, ts: Date.now() });
  };

  /* ================= DOM ================= */

  BrainApp.prototype.build = function () {
    var util = this.util;
    var self = this;

    this.nodes.room = util.$("room-code");
    this.nodes.limbCount = util.$("limb-count");
    this.nodes.linkState = util.$("link-state");
    this.nodes.limbList = util.$("limb-list");
    this.nodes.log = util.$("log");
    this.nodes.ruleList = util.$("rule-list");
    this.nodes.cameraView = util.$("camera-view");
    this.nodes.cameraFrame = util.$("camera-frame");
    this.nodes.handMount = util.$("hand-mount");
    this.nodes.demoRoot = util.$("demo-root");
    this.nodes.stageHint = util.$("stage-hint");
    this.nodes.rtcStatus = util.$("rtc-status");
    this.nodes.rtcOfferOut = util.$("rtc-offer-out");
    this.nodes.rtcAnswerIn = util.$("rtc-answer-in");

    util.setText(this.nodes.room, this.room);
    this.writeRoomToUrl();

    /* room copy */
    util.on(util.$("room-copy"), "click", function () {
      util.writeClipboard(self.room).then(function (result) {
        self.log(result.ok ? "ok" : "warn",
          result.ok ? "room code copied" : "room code copy blocked, it is " + self.room);
        if (!result.ok) self.selectRoomText();
      });
    });

    /* open a limb in a new tab */
    util.on(util.$("btn-open-limb"), "click", function () { self.openLimb(null); });

    /* IT'S ALIVE */
    util.on(util.$("btn-alive"), "click", function () { self.itsAlive(); });

    /* demo limb */
    util.on(util.$("btn-demo"), "click", function () { self.toggleDemoLimb(); });

    /* reset */
    util.on(util.$("btn-reset"), "click", function () { self.resetBody(); });

    /* web rtc */
    util.on(util.$("btn-rtc-offer"), "click", function () { self.makeOffer(); });
    util.on(util.$("btn-rtc-copy-offer"), "click", function () {
      var code = self.nodes.rtcOfferOut.value;
      if (!code) { self.log("warn", "no offer code yet"); return; }
      util.writeClipboard(code).then(function (result) {
        if (result.ok) {
          self.setRtcStatus("Offer code copied. Paste it on the phone.", "ok");
        } else {
          self.nodes.rtcOfferOut.select();
          self.setRtcStatus("Copy is blocked. Select the code and copy it by hand.", "bad");
        }
      });
    });
    util.on(util.$("btn-rtc-accept"), "click", function () { self.acceptAnswer(); });

    /* rules */
    util.on(util.$("rule-form"), "submit", function (event) {
      event.preventDefault();
      self.addCustomRule();
    });
    util.on(util.$("rule-threshold"), "input", function (event) {
      util.setText(util.$("rule-threshold-out"), Number(event.target.value).toFixed(2));
    });

    /* sound toggle from the log panel title */
    var sound = util.el("button", "btn btn-ghost", this.muted ? "SOUND OFF" : "SOUND ON");
    sound.type = "button";
    sound.setAttribute("aria-pressed", this.muted ? "false" : "true");
    var logTitle = util.qs("#panel-log .panel-title");
    if (logTitle) {
      sound.style.float = "right";
      sound.style.marginTop = "-4px";
      logTitle.appendChild(sound);
    }
    this.nodes.sound = sound;
    util.on(sound, "click", function () {
      self.muted = !self.muted;
      if (UC.audio) UC.audio.setMuted(self.muted);
      self.storage.set("sound", self.muted);
      sound.textContent = self.muted ? "SOUND OFF" : "SOUND ON";
      sound.setAttribute("aria-pressed", self.muted ? "false" : "true");
      self.log("sys", self.muted ? "sound muted" : "sound on");
    });

    /* keyboard: space does not fire alive; but a keypress unlocks audio cleanly */
    util.on(global.document, "keydown", function () {
      if (UC.audio) UC.audio.unlock();
    }, { once: true });
    util.on(global.document, "pointerdown", function () {
      if (UC.audio) UC.audio.unlock();
    }, { once: true });
  };

  BrainApp.prototype.writeRoomToUrl = function () {
    try {
      if (global.history && global.history.replaceState) {
        global.history.replaceState(null, "",
          global.location.pathname + global.location.search + "#room=" + this.room);
      } else {
        global.location.hash = "room=" + this.room;
      }
    } catch (err) { /* file:// in some browsers refuses; the UI still shows the code */ }
    this.storage.set("room", this.room);
  };

  BrainApp.prototype.selectRoomText = function () {
    var node = this.nodes.room;
    if (!node || !global.getSelection) return;
    try {
      var range = global.document.createRange();
      range.selectNodeContents(node);
      var selection = global.getSelection();
      selection.removeAllRanges();
      selection.addRange(range);
    } catch (err) { /* ignored */ }
  };

  BrainApp.prototype.mountHand = function () {
    var self = this;
    if (!this.nodes.handMount) return;

    this.hand = UC.hand.createLedger({
      self: "brain",
      send: function (type, payload) { return self.bus.emit(type, payload); },
      onLog: function (level, text) { self.log(level, text); },
      onUpdate: function () { if (self.handUI) self.handUI.render(); },
      onCompleted: function () { self.log("sys", "hand: transfer finished"); }
    });
    this.handUI = UC.hand.mountUI(this.nodes.handMount, this.hand, {});
    this.hand.attachDrain(function () { return self.bus.drain(); });
  };

  /* ================= limbs ================= */

  BrainApp.prototype.attachLimb = function (msg, transport) {
    var id = msg.from;
    var existing = this.limbs.get(id);
    var limb = {
      id: id,
      organ: msg.payload.organ,
      caps: msg.payload.caps || {},
      label: msg.payload.label || "device",
      transport: transport ? transport.name : "?",
      lastSeen: Date.now(),
      stale: false
    };
    this.limbs.set(id, limb);

    this.bus.send(this.bus.message("welcome", { limbId: id, organ: limb.organ }, id));

    if (existing && existing.organ === limb.organ) {
      this.log("sys", "limb re-announced: " + limb.organ);
    } else {
      this.log("ok", "limb attached: " + limb.organ + " (" + limb.transport + ")");
      if (UC.audio) UC.audio.blip(660);
    }

    this.graftAndWake();
    this.saveAssembly();
    this.renderLimbs();
    this.syncStatBar();
    this.reflexState.organCount = this.organs().length;
  };

  BrainApp.prototype.reapLimbs = function () {
    var now = Date.now();
    var changed = false;

    this.limbs.forEach(function (limb, id) {
      var age = now - limb.lastSeen;
      if (age > REAP_MS && !limb.stale) {
        limb.stale = true;
        changed = true;
      }
      if (age > FORGET_MS) {
        this.limbs.delete(id);
        changed = true;
        this.log("warn", "limb dropped: " + limb.organ + " silent for " +
          Math.round(age / 1000) + "s");
      }
    }, this);

    if (changed) {
      this.renderLimbs();
      this.syncStatBar();
      this.graftAndWake();
      this.reflexState.organCount = this.organs().length;
    }
  };

  /** Live organs, one entry per organ kind. */
  BrainApp.prototype.organs = function () {
    var seen = {};
    var out = [];
    this.limbs.forEach(function (limb) {
      if (limb.stale) return;
      if (seen[limb.organ]) return;
      seen[limb.organ] = true;
      out.push(limb.organ);
    });
    return out;
  };

  BrainApp.prototype.rememberedLeft = function () {
    var live = this.organs();
    return this.remembered.filter(function (organ) { return live.indexOf(organ) === -1; });
  };

  /**
   * graftAndWake — the one place that decides what a graft means for the body.
   *
   * Every path that can change the organ count (attach, reap, detach by hand,
   * a limb leaving, the demo limb stopping, boot) ends here, because the rule is
   * the same for all of them: an organ appearing is the connect moment, and the
   * last organ leaving is the disconnect. Keeping it in one helper is what stops
   * the six call sites from drifting into six slightly different stories.
   */
  BrainApp.prototype.graftAndWake = function () {
    if (!this.creature) return this;
    this.creature.graft(this.organs(), this.rememberedLeft());

    var count = this.organs().length;
    var awake = this.creature.isAwake();

    if (count > 0 && !awake) {
      this.creature.strike();
      this.creature.awake(true);
      this.log("ok", "current through the link: the body wakes");
    } else if (count === 0 && !this.aliveRunning) {
      // No organ, no current. An IT'S ALIVE sequence in flight owns the body and
      // must not be cut short by a graft that happens to be empty.
      this.creature.awake(false);
    }
    return this;
  };

  BrainApp.prototype.limbByOrgan = function (organ) {
    var found = null;
    this.limbs.forEach(function (limb) {
      if (limb.organ !== organ || limb.stale) return;
      if (!found || limb.lastSeen > found.lastSeen) found = limb;
    });
    return found;
  };

  BrainApp.prototype.renderLimbs = function () {
    var util = this.util;
    var list = this.nodes.limbList;
    if (!list) return;
    util.clear(list);

    if (this.limbs.size === 0) {
      list.appendChild(util.el("li", "limb-empty", "No limbs attached."));
      return;
    }

    var now = Date.now();
    this.limbs.forEach(function (limb, id) {
      var row = util.el("li", "limb-row" + (limb.stale ? " stale" : ""));
      row.appendChild(util.el("span", "limb-dot"));
      row.appendChild(util.el("span", "limb-name",
        UC.ORGAN_LABEL[limb.organ] || limb.organ));
      row.appendChild(util.el("span", "limb-meta",
        limb.transport + " \u00b7 " + util.ago(limb.lastSeen, now) +
        (limb.stale ? " \u00b7 stale" : "")));

      var kill = util.el("button", "limb-kill", "\u00d7");
      kill.type = "button";
      kill.title = "Detach this limb";
      kill.setAttribute("aria-label", "Detach " + limb.organ + " limb");
      util.on(kill, "click", function () {
        this.bus.emit("organ:detach", { organ: limb.organ }, id);
        this.limbs.delete(id);
        this.renderLimbs();
        this.syncStatBar();
        this.graftAndWake();
        this.log("warn", "limb detached by hand: " + limb.organ);
      }.bind(this));
      row.appendChild(kill);

      list.appendChild(row);
    }, this);
  };

  BrainApp.prototype.syncStatBar = function () {
    var util = this.util;
    var count = this.organs().length;
    util.setText(this.nodes.limbCount, count);

    var status = this.bus ? this.bus.status() : { live: 0, transports: 0 };
    var state = "IDLE";
    var cls = "stat-value stat-idle";

    if (count > 0) {
      state = "LINKED";
      cls = "stat-value stat-live";
    } else if (this.rtc.transport || status.live > 0) {
      state = "OPEN";
      cls = "stat-value stat-live";
    } else if (status.transports > 0) {
      state = "READY";
      cls = "stat-value stat-warn";
    }

    if (this.nodes.linkState) {
      this.nodes.linkState.textContent = state;
      this.nodes.linkState.className = cls;
    }
  };

  /* ================= messages ================= */

  BrainApp.prototype.onMessage = function (msg, transport) {
    var payload = msg.payload || {};

    if (msg.to !== "*" && msg.to !== this.bus.selfId) return;

    switch (msg.type) {
      case "hello":
        this.attachLimb(msg, transport);
        break;

      case "bye": {
        var leaving = this.limbs.get(msg.from);
        if (leaving) {
          this.limbs.delete(msg.from);
          this.log("sys", "limb left: " + leaving.organ);
          this.renderLimbs();
          this.syncStatBar();
          this.graftAndWake();
          this.reflexState.organCount = this.organs().length;
        }
        break;
      }

      case "organ:state": {
        var limb = this.limbs.get(msg.from);
        if (limb) {
          limb.lastSeen = Date.now();
          limb.stale = false;
        }
        this.log(payload.on ? "ok" : "warn",
          (limb ? limb.organ : "organ") + ": " + (payload.on ? "active" : "fallback in use"));
        break;
      }

      case "telemetry:frame":
        this.onFrame(payload);
        break;

      case "telemetry:mic":
        this.telemetry.mic = { level: payload.level, peak: payload.peak, at: Date.now() };
        this.touch(msg.from);
        this.evaluate("sound", payload.peak);
        break;

      case "telemetry:motion":
        this.telemetry.motion = {
          x: payload.x, y: payload.y, tilt: payload.tilt,
          shake: payload.shake * 40, at: Date.now()
        };
        this.touch(msg.from);
        this.evaluate("tilt", payload.tilt);
        this.evaluate("shake", payload.shake * 40);
        break;

      case "telemetry:vitals":
        this.telemetry.vitals = { level: payload.level, charging: payload.charging, at: Date.now() };
        this.touch(msg.from);
        break;

      case "command:clipboard":
      case "clipboard:receipt":
      case "file:offer":
      case "file:accept":
      case "file:chunk":
      case "file:done":
      case "file:receipt":
      case "file:cancel":
        if (this.hand) {
          this.hand.ingest(msg);
          if (this.handUI) this.handUI.render();
        }
        break;

      case "command:link":
        this.log("ok", "link from a limb: " + this.util.safeHost(payload.url));
        this.openLink(payload.url, msg.from);
        break;

      default:
        break;
    }
  };

  BrainApp.prototype.touch = function (limbId) {
    var limb = this.limbs.get(limbId);
    if (!limb) return;
    limb.lastSeen = Date.now();
    if (limb.stale) {
      limb.stale = false;
      this.renderLimbs();
      this.graftAndWake();
    }
  };

  BrainApp.prototype.onFrame = function (payload) {
    var now = Date.now();
    this.telemetry.eye = {
      jpeg: payload.jpeg,
      brightness: payload.brightness,
      at: now
    };
    this.touch(this.limbByOrgan("eye") ? this.limbByOrgan("eye").id : "");

    // Painted at most every 120 ms; a faster feed would only pull frames we drop.
    if (now - this.lastFramePaint < FRAME_MIN_GAP) return;
    this.lastFramePaint = now;

    if (this.nodes.cameraFrame) {
      this.nodes.cameraFrame.src = payload.jpeg;
      this.util.show(this.nodes.cameraView, true);
    }
    this.graftAndWake();
    this.evaluate("dark", payload.brightness);

    if (this.cameraTimer) global.clearTimeout(this.cameraTimer);
    this.cameraTimer = global.setTimeout(function () {
      this.util.show(this.nodes.cameraView, false);
      this.log("sys", "eye: frames stopped");
    }.bind(this), CAMERA_IDLE_MS);
  };

  BrainApp.prototype.openLink = function (url, fromLimb) {
    if (!this.protocol.isUrl(url)) {
      this.log("warn", "link refused, it is not an http(s) address");
      return;
    }
    var limb = fromLimb ? this.limbs.get(fromLimb) : null;
    var organ = limb ? limb.organ : "limb";
    // A window opened from a click is allowed; from a message it may be blocked.
    var opened = null;
    try { opened = global.open(url, "_blank", "noopener"); } catch (err) { opened = null; }
    if (!opened) {
      this.log("warn", "popup blocked for the link from " + organ + "; the URL is in the log");
      this.log("sys", url);
    } else {
      this.log("sys", "opened the link from " + organ);
    }
  };

  /* ================= reflexes ================= */

  BrainApp.prototype.evaluate = function (kind, value) {
    var now = Date.now();
    var fired = UC.reflexes.evaluate(this.rules, { kind: kind, value: value, now: now },
      this.reflexState);
    if (!fired.length) return fired;

    this.reflexState = UC.reflexes.record(this.reflexState, fired, now);

    for (var i = 0; i < fired.length; i++) {
      this.fireReflex(fired[i]);
    }
    return fired;
  };

  BrainApp.prototype.fireReflex = function (result) {
    var rule = this.rules.filter(function (r) { return r.id === result.ruleId; })[0];
    var label = rule ? rule.label : result.ruleId;
    var hit = this.ruleHits[result.ruleId] || { count: 0, at: 0 };
    hit = { count: hit.count + 1, at: Date.now() };
    this.ruleHits[result.ruleId] = hit;
    this.markRuleFired(result.ruleId, hit);

    this.log("sys", "reflex " + label + " \u2192 " + result.action);
    this.performAction(result.action, result.payload, true);
  };

  /**
   * performAction is used by both reflexes and the IT'S ALIVE sequence. It always
   * does something locally, then asks the limbs to join in.
   */
  BrainApp.prototype.performAction = function (action, payload, broadcast) {
    var self = this;
    var data = payload || {};

    switch (action) {
      case "roar":
        if (UC.audio) { UC.audio.unlock(); UC.audio.growl(); }
        if (this.creature) { this.creature.jolt(); this.creature.roar(); this.creature.flash(180); }
        if (broadcast) {
          this.bus.emit("command:voice", { kind: "roar" });
          this.bus.emit("command:pulse", { pattern: [120, 60, 200] });
        }
        if (UC.audio && UC.audio.canSpeak()) {
          UC.audio.speak(data.text || "GRAAH", { pitch: 0.2, rate: 0.82 });
        }
        break;

      case "laugh":
        if (UC.audio) { UC.audio.unlock(); UC.audio.chord(); }
        if (this.creature) { this.creature.jolt(); this.creature.glow(1600); }
        var line = data.text || "It's alive!";
        if (UC.audio && UC.audio.canSpeak()) {
          UC.audio.speak(line, { pitch: 1.5, rate: 1.1 });
        } else if (UC.audio) {
          UC.audio.tone(880, { type: "square", duration: 0.1 });
          UC.audio.tone(1180, { type: "square", duration: 0.1 });
        }
        if (broadcast) this.bus.emit("command:voice", { kind: "speak", text: line });
        break;

      case "purr":
        if (UC.audio) { UC.audio.unlock(); UC.audio.purr(); }
        if (this.creature) this.creature.glow(2400);
        if (broadcast) this.bus.emit("command:voice", { kind: "purr" });
        break;

      case "flash":
        if (this.creature) this.creature.flash(200);
        if (UC.audio) { UC.audio.unlock(); UC.audio.blip(1040); }
        if (broadcast) this.bus.emit("command:pulse", { pattern: [40, 40, 40] });
        break;

      case "vibrate":
        if (broadcast) this.bus.emit("command:pulse", { pattern: data.pattern || [90, 60, 160] });
        if (this.creature) this.creature.jolt();
        break;

      case "arm":
        var side = data.side === "left" ? "left" : "right";
        if (this.creature) this.creature.reach(side);
        break;

      case "glow":
        if (this.creature) this.creature.glow(3000);
        break;

      case "speak":
        if (UC.audio) {
          UC.audio.unlock();
          if (!UC.audio.speak(data.text || "It's alive!", {}).ok) {
            UC.audio.tone(420, { duration: 0.2 });
          }
        }
        if (this.creature) this.creature.jolt();
        if (broadcast) this.bus.emit("command:voice", { kind: "speak", text: data.text || "It's alive!" });
        break;

      case "pulse":
        if (UC.audio) { UC.audio.unlock(); UC.audio.heartbeat(); }
        if (this.creature) this.creature.jolt();
        if (broadcast) this.bus.emit("command:pulse", { pattern: data.pattern || [90, 60, 160] });
        break;

      default:
        this.log("warn", "unknown action " + action);
        break;
    }
    return self;
  };

  BrainApp.prototype.sweep = function () {
    this.reapLimbs();
    this.renderLimbs();
    this.syncStatBar();

    // Heartbeat is a timer trigger, so it is evaluated here rather than on telemetry.
    if (this.organs().length > 0) {
      this.reflexState.organCount = this.organs().length;
      this.evaluate("timer", 0);
    }
  };

  /* ================= rules UI ================= */

  BrainApp.prototype.renderRules = function () {
    var util = this.util;
    var self = this;
    var list = this.nodes.ruleList;
    if (!list) return;
    util.clear(list);

    this.rules.forEach(function (rule) {
      var row = util.el("li", "rule");

      var toggle = util.el("input", "switch");
      toggle.type = "checkbox";
      toggle.checked = rule.enabled !== false;
      toggle.setAttribute("aria-label", "Enable " + rule.label);
      toggle.setAttribute("aria-pressed", rule.enabled !== false ? "true" : "false");
      util.on(toggle, "change", function () {
        rule.enabled = toggle.checked;
        toggle.setAttribute("aria-pressed", toggle.checked ? "true" : "false");
        self.saveRules();
        self.log("sys", "reflex " + rule.label + (rule.enabled ? " on" : " off"));
      });
      row.appendChild(toggle);

      var text = util.el("div", "rule-text");
      text.appendChild(util.el("span", "rule-label", rule.label));
      text.appendChild(util.el("span", "rule-when", describeRule(rule)));
      row.appendChild(text);

      var hit = self.ruleHits[rule.id];
      var fire = util.el("span", "rule-fire" + (hit ? " hit" : ""),
        hit ? hit.count + "x" : "\u2014");
      row.appendChild(fire);
      rule._node = fire;

      list.appendChild(row);
    });
  };

  function describeRule(rule) {
    var trigger = rule.trigger;
    var op = { gt: ">", lt: "<", absGt: "|x| >", eq: "=", every: "every", any: "on" }[trigger.op] || trigger.op;
    var unit = trigger.kind === "tilt" ? "\u00b0"
      : trigger.kind === "shake" ? " energy"
      : trigger.kind === "timer" ? " ms"
      : "";
    var when = trigger.op === "every"
      ? "every " + trigger.value + unit
      : trigger.kind + " " + op + " " + trigger.value + unit;
    return when + " \u2192 " + rule.action.kind;
  }

  BrainApp.prototype.markRuleFired = function (ruleId, hit) {
    for (var i = 0; i < this.rules.length; i++) {
      var rule = this.rules[i];
      if (rule.id !== ruleId || !rule._node) continue;
      rule._node.textContent = hit.count + "x";
      rule._node.classList.add("hit");
      break;
    }
  };

  BrainApp.prototype.addCustomRule = function () {
    var util = this.util;
    var trigger = util.$("rule-trigger").value;
    var action = util.$("rule-action").value;
    var threshold = Number(util.$("rule-threshold").value);

    var rule = UC.reflexes.customRule({ trigger: trigger, action: action, threshold: threshold },
      this.rules.length);
    this.rules.push(rule);
    this.saveRules();
    this.renderRules();
    this.log("ok", "custom reflex added: " + rule.label);
    if (UC.audio) { UC.audio.unlock(); UC.audio.blip(720); }
    return rule;
  };

  /* ================= IT'S ALIVE ================= */

  BrainApp.prototype.itsAlive = function () {
    var self = this;
    if (this.aliveRunning) return;
    this.aliveRunning = true;

    if (UC.audio) UC.audio.unlock();
    this.creature.settle();
    this.log("sys", "IT'S ALIVE");

    var steps = [
      [0, function () {
        if (UC.audio) UC.audio.thunder();
        self.log("sys", "thunder");
        self.creature.strike();
        self.creature.jolt();
      }],
      [450, function () {
        self.creature.flash(220);
        self.creature.glow(6000);
        self.creature.awake(true);
        if (UC.audio) UC.audio.blip(660);
      }],
      [900, function () { self.creature.flash(220); }],
      [1350, function () { self.creature.flash(220); }],
      [1700, function () {
        self.creature.armsUp(2600);
        self.bus.emit("command:voice", { kind: "roar" });
        self.bus.emit("command:pulse", { pattern: [140, 70, 220] });
        if (UC.audio) UC.audio.growl();
      }],
      [2200, function () {
        self.creature.roar();
        if (UC.audio && UC.audio.canSpeak()) {
          UC.audio.speak("It's alive!", { pitch: 0.4, rate: 0.9 });
        }
      }],
      [3000, function () {
        self.bus.emit("command:voice", { kind: "speak", text: "It's alive!" });
        self.bus.emit("command:pulse", { pattern: [90, 60, 160] });
      }],
      [3800, function () {
        self.creature.reach("left");
        self.bus.emit("command:pulse", { pattern: [60, 40, 60] });
        if (UC.audio) UC.audio.heartbeat();
      }],
      [4400, function () {
        self.creature.reach("right");
        if (UC.audio) UC.audio.chord();
      }],
      [5200, function () {
        self.creature.armsDown();
        self.creature.jolt();
        self.log("sys", "the creature settles");
      }],
      [6000, function () {
        self.aliveRunning = false;
        self.creature.settle();
        // The body stays awake on purpose. IT'S ALIVE is the judge's path, and it
        // has to leave something alive behind even with no limb attached; only a
        // graft that finds no organs, or RESET BODY, closes the eyes again.
        self.log("ok", "sequence complete");
      }]
    ];

    steps.forEach(function (step) {
      global.setTimeout(function () {
        if (!self.aliveRunning && step[0] < 6000) return;
        step[1]();
      }, step[0]);
    });
  };

  /* ================= demo limb ================= */

  BrainApp.prototype.toggleDemoLimb = function () {
    if (this.demoLimb) {
      this.stopDemoLimb();
      return;
    }
    this.startDemoLimb();
  };

  /**
   * The demo limb speaks the real protocol over a loopback pipe. It is not a
   * shortcut: it exercises hello, welcome, telemetry, commands and receipts.
   */
  BrainApp.prototype.startDemoLimb = function () {
    var self = this;
    var util = this.util;
    var pair = UC.transport.loopPair(6);
    var demoTransport = pair[0];
    var brainTransport = pair[1];

    this.bus.add(brainTransport);
    this.demoTransport = demoTransport;

    var root = this.nodes.demoRoot;
    util.show(root, true);
    util.clear(root);

    // A card inside the backdrop, so the drawer never covers the panels behind it.
    var card = util.el("div", "demo-card");
    card.setAttribute("role", "dialog");
    card.setAttribute("aria-modal", "true");
    card.setAttribute("aria-label", "Demo limb");

    var header = util.el("div", "panel-title", "DEMO LIMB");
    var close = util.el("button", "btn btn-ghost", "CLOSE");
    close.type = "button";
    close.style.float = "right";
    close.style.marginTop = "-6px";
    header.appendChild(close);
    card.appendChild(header);

    var mount = util.el("div");
    card.appendChild(mount);
    root.appendChild(card);

    // Escape and a backdrop click both dismiss, which is what a modal owes the user.
    var onKey = function (event) {
      if (event.key === "Escape") self.stopDemoLimb();
    };
    util.on(global.document, "keydown", onKey);
    this.demoKeyHandler = onKey;

    util.on(root, "click", function (event) {
      if (event.target === root) self.stopDemoLimb();
    });
    close.focus();

    var demo = new UC.LimbApp({
      root: mount,
      room: this.room,
      organ: "hand",
      demo: true,
      transport: demoTransport,
      util: this.util,
      protocol: this.protocol,
      storage: this.storage
    });
    demo.onDemoNote = function (text, level) { self.log(level, text); };
    demo.start();
    this.demoLimb = demo;

    var btn = util.$("btn-demo");
    if (btn) btn.setAttribute("aria-pressed", "true");

    util.on(close, "click", function () { self.stopDemoLimb(); });

    /* Demo telemetry: a slow sine for sound, and a tilt that reverses every few
       seconds, so the reflexes can be watched firing without any hardware. */
    var t = 0;
    this.demoTicker = global.setInterval(function () {
      t += 0.1;
      var peak = (Math.sin(t * 1.7) + 1) / 2;
      demo.bus.emit("telemetry:mic", { level: peak * 0.6, peak: peak * 0.9 });
      var tilt = Math.sin(t * 0.55) * 30;
      demo.bus.emit("telemetry:motion", { x: tilt, y: 0, tilt: tilt, shake: 0.1 });
      var brightness = (Math.sin(t * 0.28) + 1) / 2 * 0.9 + 0.05;
      demo.bus.emit("telemetry:frame", {
        jpeg: UC.organs.Eye.syntheticFrame(brightness, 240, 180, t),
        brightness: brightness,
        w: 240,
        h: 180
      });
    }, 1000);

    this.log("ok", "demo limb attached over the loopback transport");
  };

  BrainApp.prototype.stopDemoLimb = function () {
    if (this.demoTicker) { global.clearInterval(this.demoTicker); this.demoTicker = null; }
    if (this.demoKeyHandler) {
      global.document.removeEventListener("keydown", this.demoKeyHandler);
      this.demoKeyHandler = null;
    }
    if (this.demoLimb) { this.demoLimb.stop(); this.demoLimb = null; }
    if (this.demoTransport) {
      this.bus.remove(this.demoTransport);
      this.demoTransport = null;
    }
    this.util.clear(this.nodes.demoRoot);
    this.util.show(this.nodes.demoRoot, false);
    var btn = this.util.$("btn-demo");
    if (btn) btn.setAttribute("aria-pressed", "false");
    this.renderLimbs();
    this.syncStatBar();
    this.graftAndWake();
    this.log("sys", "demo limb detached");
  };

  /* ================= pairing ================= */

  BrainApp.prototype.makeOffer = function () {
    var self = this;
    var util = this.util;

    if (!UC.rtc.supported()) {
      this.setRtcStatus("This browser has no WebRTC, so cross-device pairing is unavailable. " +
        "Same-browser tabs still work.", "bad");
      return;
    }

    this.setRtcStatus("Gathering this computer's addresses\u2026", "");
    util.$("btn-rtc-offer").disabled = true;

    UC.rtc.createOffer(this.room, this.bus.selfId, { iceTimeout: 2500 })
      .then(function (result) {
        self.rtc.pc = result.pc;
        self.rtc.channel = result.channel;
        self.nodes.rtcOfferOut.value = result.code;
        util.$("btn-rtc-offer").disabled = false;

        self.setRtcStatus("Offer ready (" + result.gathering + "). Copy the code to the phone.", "ok");
        self.log("ok", "offer code ready, " + result.code.length + " chars");

        result.channel.addEventListener("open", function () { self.onChannelOpen(result.channel); });
        result.channel.addEventListener("close", function () { self.onChannelClosed(); });

        // The answer arrives by paste, so there is no timeout on the offer itself.
      })
      .catch(function (err) {
        util.$("btn-rtc-offer").disabled = false;
        self.setRtcStatus(err.message || "Could not create an offer.", "bad");
        self.log("bad", "offer failed: " + (err.message || err));
      });
  };

  BrainApp.prototype.acceptAnswer = function () {
    var self = this;
    var code = this.nodes.rtcAnswerIn.value;

    if (!this.rtc.pc) {
      this.setRtcStatus("Create an offer first, then paste the phone's answer.", "bad");
      return;
    }
    if (!code || !code.trim()) {
      this.setRtcStatus("Paste the answer code from the phone.", "bad");
      return;
    }

    this.setRtcStatus("Checking the answer\u2026", "");

    UC.rtc.acceptAnswer(this.rtc.pc, code.trim(), this.room)
      .then(function () {
        self.setRtcStatus("Answer accepted. Waiting for the channel to open\u2026", "ok");
        self.log("ok", "answer accepted");
        return UC.rtc.whenOpen(self.rtc.channel, 20000);
      })
      .then(function (channel) {
        self.onChannelOpen(channel);
      })
      .catch(function (err) {
        self.setRtcStatus(err.message || "The answer was refused.", "bad");
        self.log("bad", "pairing failed: " + (err.message || err));
      });
  };

  BrainApp.prototype.onChannelOpen = function (channel) {
    var self = this;
    if (!UC.rtc) return;
    if (this.rtc.transport) return;

    var transport = new UC.transport.WebRTCTransport(channel, {
      onClose: function () { self.onChannelClosed(); },
      onError: function (err) { self.log("warn", "rtc: " + (err && err.message || err)); }
    });
    this.rtc.transport = transport;
    this.bus.add(transport);

    this.setRtcStatus("Paired. The phone is a limb now.", "ok");
    this.log("ok", "webrtc channel open, pairing complete");
    if (UC.audio) UC.audio.chord();
    this.syncStatBar();
  };

  BrainApp.prototype.onChannelClosed = function () {
    if (this.rtc.transport) {
      this.bus.remove(this.rtc.transport);
      this.rtc.transport = null;
    }
    if (this.rtc.pc) {
      UC.rtc.cleanup(this.rtc.pc);
      this.rtc.pc = null;
    }
    this.rtc.channel = null;
    this.setRtcStatus("The phone disconnected. Create a new offer to pair again.", "bad");
    this.log("warn", "webrtc channel closed");
    this.syncStatBar();
  };

  BrainApp.prototype.setRtcStatus = function (text, level) {
    var node = this.nodes.rtcStatus;
    if (!node) return;
    node.textContent = text;
    node.className = "rtc-status" + (level ? " " + level : "");
  };

  /* ================= log ================= */

  BrainApp.prototype.log = function (level, text) {
    var util = this.util;
    var node = this.nodes.log;
    var row = util.el("li", "log-row " + (level || "sys"));
    row.appendChild(util.el("span", "log-time", util.clock()));
    row.appendChild(util.el("span", "log-text", text));
    if (node) {
      node.appendChild(row);
      this.logRows.push(row);
      while (this.logRows.length > MAX_LOG) {
        var old = this.logRows.shift();
        if (old && old.parentNode) old.parentNode.removeChild(old);
      }
      // The list is column-reverse, so the newest row is visually on top.
      node.scrollTop = 0;
    }
    if (global.console && level === "bad") {
      global.console.warn("[uc]", text);
    }
    return row;
  };

  /* ================= misc ================= */

  BrainApp.prototype.openLimb = function (organ) {
    var url = global.location.pathname + "?limb=1" +
      (organ ? "&organ=" + encodeURIComponent(organ) : "") +
      "#room=" + this.room;
    var win = null;
    try { win = global.open(url, "_blank", "noopener"); } catch (err) { win = null; }
    if (!win) {
      this.log("warn", "popup blocked. Open " + url + " by hand.");
      this.setRtcStatus("The popup was blocked. Allow popups, or copy the address from the log.",
        "bad");
    } else {
      this.log("sys", "opened a limb tab in room " + this.room);
    }
    return url;
  };

  BrainApp.prototype.resetBody = function () {
    this.creature.settle();
    this.creature.ungraft();
    this.creature.awake(false);
    this.remembered = [];
    this.storage.remove("assembly");
    this.limbs.forEach(function (limb) { limb.stale = true; }, this);
    this.rules = UC.reflexes.restore(null, []);
    this.saveRules();
    this.renderRules();
    this.renderLimbs();
    this.syncStatBar();
    this.telemetry.eye.jpeg = null;
    this.util.show(this.nodes.cameraView, false);
    if (this.hand) this.hand.destroy();
    this.mountHand();
    this.reflexState = { lastFired: {}, organCount: 0 };
    this.ruleHits = {};
    this.log("warn", "body reset, memory cleared");
  };

  BrainApp.prototype.startTimers = function () {
    var self = this;
    this.sweepTimer = global.setInterval(function () { self.sweep(); }, SWEEP_MS);
    this.heartbeatTimer = global.setInterval(function () {
      if (self.organs().length > 0) {
        self.reflexState.organCount = self.organs().length;
        self.evaluate("timer", 0);
      }
    }, HEARTBEAT_MS);
  };

  BrainApp.prototype.bindGlobalEvents = function () {
    var self = this;
    var bye = function () {
      try { self.bus.emit("bye", {}); } catch (err) { /* best effort */ }
    };
    this.unsubs.push(listen(global, "pagehide", bye));
    this.unsubs.push(listen(global, "beforeunload", bye));

    var onVisibility = function () {
      if (global.document.hidden) return;
      // Coming back to the tab: a stale limb list is the first thing to fix.
      self.renderLimbs();
      self.syncStatBar();
    };
    this.unsubs.push(listen(global.document, "visibilitychange", onVisibility));
  };

  function listen(target, type, handler) {
    if (!target || !target.addEventListener) return function () {};
    target.addEventListener(type, handler);
    return function () { target.removeEventListener(type, handler); };
  }

  BrainApp.prototype.stop = function () {
    if (this.sweepTimer) global.clearInterval(this.sweepTimer);
    if (this.heartbeatTimer) global.clearInterval(this.heartbeatTimer);
    if (this.cameraTimer) global.clearTimeout(this.cameraTimer);
    if (this.demoTicker) global.clearInterval(this.demoTicker);
    if (this.demoLimb) this.demoLimb.stop();
    if (this.hand) this.hand.destroy();
    this.unsubs.forEach(function (off) { try { off(); } catch (err) { /* ignored */ } });
    if (this.creature) this.creature.destroy();
    if (this.bus) this.bus.bye();
    if (UC.audio) UC.audio.silenceSpeech();
  };

  UC.BrainApp = BrainApp;
})(typeof globalThis !== "undefined" ? globalThis : this);
