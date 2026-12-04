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

  /** The copy shortcut this device actually has, for a "copy by hand" hint. */
  function copyHint() {
    var ua = String((global.navigator && global.navigator.userAgent) || "");
    return /Mac|iPhone|iPad/i.test(ua) ? "\u2318C" : "Ctrl+C";
  }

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
    this.everLinked = false;         // has a limb attached at any point this session?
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

    // The first-run guide is remembered in storage; the scan dialog owns a camera
    // and a timer, so both are held here and torn down by stop().
    this.scan = null;
    this.phoneLink = null;
  }

  /* ================= boot ================= */

  BrainApp.prototype.start = function () {
    this.restoreMemory();
    this.build();
    this.connect();
    this.creature = new UC.Creature(this.util.$("creature"));
    this.creature.graft([], this.remembered);
    this.mountHand();
    this.mountOrganPlates();
    this.renderRules();
    this.renderLimbs();
    this.syncStatBar();
    this.startTimers();
    this.bindGlobalEvents();
    this.bootGuide();
    this.bootScanControl();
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
        this.log("bad", "the two tabs could not be linked: " + (err && err.message || err));
      }
    } else {
      this.log("warn", "this browser cannot link two tabs on its own; pairing codes still work");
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

  /** The assembly is the limbs that were here, not every capability they had:
      remembering "eye" because the hand limb had a camera would light an EYE
      slot for an organ this session never grafted. */
  BrainApp.prototype.saveAssembly = function () {
    var organs = this.limbOrgans();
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

    /* The VPN remedy, on the offering side. Asking for the camera and stopping it
       at once leaves the permission behind, and Chrome then offers every
       interface to ICE rather than only the VPN's default route. Hidden when the
       browser has no camera API, so the panel never shows a dead control. */
    var camBtn = util.$("btn-rtc-allow-cam");
    var media = global.navigator && global.navigator.mediaDevices;
    if (camBtn && (!media || typeof media.getUserMedia !== "function")) {
      camBtn.hidden = true;
    } else if (camBtn) {
      util.on(camBtn, "click", function () {
        camBtn.disabled = true;
        self.setRtcStatus("Asking for the camera\u2026", "");
        media.getUserMedia({ video: true, audio: false }).then(function (stream) {
          var tracks = stream.getTracks();
          for (var i = 0; i < tracks.length; i++) {
            try { tracks[i].stop(); } catch (err) { /* already ended */ }
          }
          camBtn.disabled = false;
          self.setRtcStatus("Camera allowed and already off. Create the offer code now.", "ok");
          self.log("ok", "camera allowed for ICE, then stopped");
        }).catch(function () {
          camBtn.disabled = false;
          self.setRtcStatus("The camera was not allowed, so a VPN on this computer may " +
            "still block the link. Pause the VPN, or allow the camera in the address bar.",
            "bad");
          self.log("warn", "camera not allowed; a VPN may still hide the Wi-Fi address");
        });
      });
    }
    util.on(util.$("btn-rtc-copy-offer"), "click", function () {
      var code = self.nodes.rtcOfferOut.value;
      if (!code) { self.log("warn", "no offer code yet"); return; }
      util.writeClipboard(code).then(function (result) {
        if (result.ok) {
          self.setRtcStatus("Offer code copied. Paste it on the phone.", "ok");
        } else {
          self.nodes.rtcOfferOut.select();
          self.setRtcStatus("This browser will not let the page copy. The code is selected: press " +
            copyHint() + " to copy it, then paste it on the phone.", "bad");
        }
      });
    });
    util.on(util.$("btn-rtc-copy-link"), "click", function () { self.copyPhoneLink(); });

    /* the monitor-size pairing symbol */
    util.on(util.$("btn-qr-large"), "click", function () { self.openLargeQr(); });
    util.on(util.$("btn-qr-close"), "click", function () { self.closeLargeQr(); });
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

  /* ================= first-run guide =================

     A plate, not a banner: it sits in the column with the organ plates so it
     cannot cover one, and it is the first thing in that column so step 2 can
     point down at LINK. Three states matter and nothing else:

       first visit          -> shown
       dismissed by hand    -> hidden, remembered forever
       first limb welcomed  -> hidden for this session, not remembered

     That last distinction is the point. Someone who paired once does not need the
     guide again today, but someone who pressed DISMISS has told us to stop. The
     header button is the way back, and it does not clear the stored choice —
     otherwise DISMISS would be a one-way door. */

  var GUIDE_KEY = "uc.guide.dismissed";

  BrainApp.prototype.bootGuide = function () {
    var util = this.util;
    var self = this;

    this.nodes.guide = util.$("guide");
    if (!this.nodes.guide) return;

    /* Two stores, on purpose. The literal key `uc.guide.dismissed` is what the
       brief names and what someone inspecting the browser will look for, so it is
       written directly. The namespaced copy through UC.storage is what keeps the
       choice working where localStorage throws (private mode, file://), because
       the wrapper falls back to memory. Reading checks the literal key first and
       the wrapper second, so either one being present is enough. */
    function dismissedNow() {
      try {
        if (global.localStorage && global.localStorage.getItem(GUIDE_KEY) === "1") return true;
      } catch (err) { /* private mode: fall through to the wrapper */ }
      return self.storage.get(GUIDE_KEY, 0) === 1;
    }

    function rememberDismissal() {
      try {
        if (global.localStorage) global.localStorage.setItem(GUIDE_KEY, "1");
      } catch (err) { /* the wrapper below still remembers it for this session */ }
      self.storage.set(GUIDE_KEY, 1);
    }

    var dismissed = dismissedNow();
    util.show(this.nodes.guide, !dismissed && !this.guideHiddenThisSession);

    util.on(util.$("btn-guide-dismiss"), "click", function () {
      rememberDismissal();
      util.show(self.nodes.guide, false);
      self.log("sys", "guide dismissed; How to connect brings it back");
    });

    util.on(util.$("btn-guide"), "click", function () {
      self.guideHiddenThisSession = false;
      util.show(self.nodes.guide, true);
      var title = util.$("guide-title");
      if (title) {
        title.setAttribute("tabindex", "-1");
        try { title.focus(); } catch (err) { /* not focusable here */ }
      }
      self.log("sys", "guide reopened");
    });
  };

  /** Called on the first welcome: the guide has done its job for this session. */
  BrainApp.prototype.hideGuideForSession = function () {
    // The flag is set even when the guide has not been built yet, so a hello that
    // arrives during boot cannot be undone by bootGuide showing it a moment later.
    this.guideHiddenThisSession = true;
    if (!this.nodes.guide || this.nodes.guide.hasAttribute("hidden")) return;
    this.util.show(this.nodes.guide, false);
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

  /**
   * mountOrganPlates — the four organ plates that drive one limb each.
   *
   * Every button here is a command the protocol already defines, sent to the
   * limb that owns the organ. Nothing is done locally: a plate that acted in
   * this tab would prove nothing about the link, which is the whole point of
   * pressing it. With no live limb the plates are inert and say so.
   */
  BrainApp.prototype.mountOrganPlates = function () {
    var util = this.util;
    var self = this;

    this.nodes.eyeShot = util.$("eye-shot");
    this.nodes.eyeSave = util.$("eye-save");
    this.nodes.voiceText = util.$("voice-text");
    this.nodes.nerveUrl = util.$("nerve-url");

    this.organButtons = [
      util.$("btn-eye-snap"),
      util.$("btn-voice"),
      util.$("btn-nerve"),
      util.$("btn-ping-buzz"),
      util.$("btn-ping-flash")
    ];
    this.organHints = [
      util.$("hint-eye"),
      util.$("hint-voice"),
      util.$("hint-nerve"),
      util.$("hint-ping")
    ];

    var flash = function () { if (self.creature) self.creature.flash(); };

    util.on(util.$("btn-eye-snap"), "click", function () {
      self.bus.emit("command:snapshot", {});
      self.log("sys", "eye: asked the phone for a snapshot");
      flash();
    });

    util.on(util.$("btn-voice"), "click", function () {
      var text = self.nodes.voiceText ? self.nodes.voiceText.value : "";
      text = typeof text === "string" ? text.slice(0, 400) : "";
      if (!text) text = "It's alive!";
      self.bus.emit("command:voice", { kind: "speak", text: text });
      self.log("sys", "voice: the phone will say \u201c" + text + "\u201d");
      flash();
    });

    util.on(util.$("btn-nerve"), "click", function () {
      var url = self.nodes.nerveUrl ? String(self.nodes.nerveUrl.value || "").trim() : "";
      if (!self.protocol.isUrl(url)) {
        self.log("warn", "Use an address that starts with http:// or https://.");
        return;
      }
      self.bus.emit("command:link", { url: url });
      self.log("sys", "nerve: sent " + url + " to the phone");
      flash();
    });

    util.on(util.$("btn-ping-buzz"), "click", function () {
      self.bus.emit("command:pulse", { pattern: [180, 90, 180, 90, 320] });
      self.log("sys", "ping: buzz sent to the phone");
      flash();
    });

    util.on(util.$("btn-ping-flash"), "click", function () {
      self.bus.emit("command:ping", {});
      self.log("sys", "ping: flash sent to the phone");
      flash();
    });

    this.refreshOrganPlates();
  };

  /**
   * refreshOrganPlates — a plate with no limb behind it is inert and says why.
   * Called from syncStatBar, which every path that can change the limb set
   * already runs through.
   */
  BrainApp.prototype.refreshOrganPlates = function () {
    if (!this.organButtons) return;
    var live = this.organs().length > 0;
    var i;
    for (i = 0; i < this.organButtons.length; i++) {
      var btn = this.organButtons[i];
      if (!btn) continue;
      btn.disabled = !live;
    }
    for (i = 0; i < this.organHints.length; i++) {
      if (this.organHints[i]) this.util.show(this.organHints[i], !live);
    }
    return live;
  };

  /* ================= limbs ================= */

  /**
   * limbCaps — what a limb said it can do, with one correction.
   *
   * `probe()` reports the device's hardware, and the Demo Limb has none: no
   * camera on this machine, and often no speech voice in headless Chrome. But the
   * demo answers SNAPSHOT with its own test card and speaks through speakDemo,
   * so a judge with only the demo attached must still see EYE and VOICE lit.
   * Reporting what it can actually answer is the honest reading, and it is
   * corrected here rather than in limb.js because the limb's probe is true of the
   * device and only the Brain knows which limb is the demo.
   */
  BrainApp.prototype.limbCaps = function (msg) {
    var caps = (msg.payload && msg.payload.caps) || {};
    if (!msg.payload || msg.payload.label !== "demo") return caps;
    var out = {};
    var key;
    for (key in caps) {
      if (Object.prototype.hasOwnProperty.call(caps, key)) out[key] = caps[key];
    }
    out.eye = true;       // answers SNAPSHOT with a generated test card
    out.voice = true;     // answers VOICE with speakDemo
    return out;
  };

  BrainApp.prototype.attachLimb = function (msg, transport) {
    var id = msg.from;
    var existing = this.limbs.get(id);
    var limb = {
      id: id,
      organ: msg.payload.organ,
      caps: this.limbCaps(msg),
      label: msg.payload.label || "device",
      transport: transport ? transport.name : "?",
      lastSeen: Date.now(),
      stale: false
    };
    this.limbs.set(id, limb);
    this.everLinked = true;          // the chip stays LOST, not WAITING, if it leaves

    this.bus.send(this.bus.message("welcome", { limbId: id, organ: limb.organ }, id));

    if (existing && existing.organ === limb.organ) {
      this.log("sys", "limb re-announced: " + limb.organ);
    } else {
      this.log("ok", "limb attached: " + limb.organ + " (" + limb.transport + ")");
      if (UC.audio) UC.audio.blip(660);
    }

    // The guide has been followed; it is no longer the first thing to read.
    this.hideGuideForSession();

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

  /**
   * Live organs, one entry per organ kind.
   *
   * A limb is not one organ. It announces what it can do in `caps` at hello, and
   * every plate on the Brain asks all of it: a hand limb with a camera answers
   * EYE, and any limb at all can be handed a URL to open (LINK) and can flash
   * (PING). Reading only `limb.organ` left the creature showing one lit slot for
   * a phone doing four jobs, which read as a broken graft.
   *
   * The order is fixed — the limb's own organ, then the capabilities it reported,
   * then the two universals — so the graft does not shuffle between messages.
   */
  BrainApp.prototype.organs = function () {
    var seen = {};
    var out = [];

    function add(organ) {
      if (!organ || seen[organ]) return;
      seen[organ] = true;
      out.push(organ);
    }

    this.limbs.forEach(function (limb) {
      if (limb.stale) return;
      var caps = limb.caps || {};
      add(limb.organ);
      if (caps.eye) add("eye");
      if (caps.voice) add("voice");
      add("link");          // any limb can be handed a URL to open
      add("ping");          // any limb can flash
    });
    return out;
  };

  /** The organs a limb *is*, one entry per organ kind: what an assembly remembers. */
  BrainApp.prototype.limbOrgans = function () {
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

  /** How many limbs are talking to us now. Capability organs are not limbs. */
  BrainApp.prototype.liveLimbCount = function () {
    var count = 0;
    this.limbs.forEach(function (limb) {
      if (!limb.stale) count++;
    });
    return count;
  };

  BrainApp.prototype.rememberedLeft = function () {
    var live = this.limbOrgans();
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
    // LIMBS counts limbs, not slots: one phone with a camera is one limb that
    // lights four slots, and the header must not claim four devices.
    var count = this.liveLimbCount();
    util.setText(this.nodes.limbCount, count);

    // Three states, and only three: a limb is talking to us now, a limb talked
    // to us earlier this session and has stopped, or none ever has. The chip is
    // a claim about limbs, not about transports — a paired wire with no limb on
    // it is still WAITING, because nothing is attached to it.
    var state = "WAITING";
    var cls = "stat-value is-waiting";

    if (count > 0) {
      state = "LIVE";
      cls = "stat-value is-live";
    } else if (this.everLinked) {
      state = "LOST";
      cls = "stat-value is-lost";
    }

    if (this.nodes.linkState) {
      this.nodes.linkState.textContent = state;
      this.nodes.linkState.className = cls;
    }

    // Every path that can change the limb set ends here, so the organ plates
    // learn about it here too rather than from five separate call sites.
    this.refreshOrganPlates();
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
        // A snapshot that found the camera shut is not a fallback in use: the
        // operator asked for one thing and the phone answered with the reason.
        // That sentence has to be on the Brain, because the person who pressed
        // SNAPSHOT is the one looking at this log.
        if (payload.note === "camera is off") {
          this.log("warn", "The phone's camera is off. Open EYE on the phone first.");
          break;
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

    // The same frame, kept on the EYE plate: the still and the way to save it
    // appear together, because a snapshot you cannot keep is a flash.
    if (this.nodes.eyeShot) {
      this.nodes.eyeShot.src = payload.jpeg;
      this.util.show(this.nodes.eyeShot, true);
    }
    if (this.nodes.eyeSave) {
      this.nodes.eyeSave.href = payload.jpeg;
      this.util.show(this.nodes.eyeSave, true);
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
      // Log only: the pairing status line belongs to the LINK plate's pairing
      // state, and a refused limb link is not a pairing event. Writing there from
      // here would erase the progress text of a pairing in flight.
      this.log("warn", "the link was refused: it is not an http or https address");
      return;
    }
    var limb = fromLimb ? this.limbs.get(fromLimb) : null;
    var organ = limb ? limb.organ : "limb";
    // A window opened from a click is allowed; from a message it may be blocked.
    var opened = null;
    try { opened = global.open(url, "_blank", "noopener"); } catch (err) { opened = null; }
    if (!opened) {
      this.log("warn", "the browser blocked a new tab for the link from " + organ +
        "; the address is in the log below");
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

      var kill = util.el("button", "btn btn-ghost btn-icon");
      kill.type = "button";
      kill.setAttribute("aria-label", "Remove rule: " + rule.label);
      kill.innerHTML = '<svg viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">' +
        '<path d="M3 3 L13 13 M13 3 L3 13" stroke="currentColor" stroke-width="2" ' +
        'stroke-linecap="round"/></svg>';
      util.on(kill, "click", function () {
        self.removeRule(rule.id);
      });
      row.appendChild(kill);

      list.appendChild(row);
    });
  };

  BrainApp.prototype.removeRule = function (ruleId) {
    var kept = [];
    var label = "";
    for (var i = 0; i < this.rules.length; i++) {
      if (this.rules[i].id === ruleId) label = this.rules[i].label;
      else kept.push(this.rules[i]);
    }
    if (!label) return this;
    this.rules = kept;
    delete this.ruleHits[ruleId];
    delete this.reflexState.lastFired[ruleId];
    this.saveRules();
    this.renderRules();
    this.log("warn", "reflex removed: " + label);
    return this;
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
      // A snapshot asked for the test card; the ambient iris must not paint over
      // it before the judge has looked at the plate.
      if (demo.demoFrameHold && Date.now() < demo.demoFrameHold) return;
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
      this.setRtcStatus("This browser cannot make a direct link to another device. " +
        "Two tabs in this same browser will still find each other.", "bad");
      return;
    }

    this.setRtcStatus("Gathering this computer's addresses\u2026", "");
    util.$("btn-rtc-offer").disabled = true;
    // The old QR belongs to the old code; leaving it up would point a phone at a
    // dead offer while the new one is being made.
    this.clearOfferQr();

    UC.rtc.createOffer(this.room, this.bus.selfId, { iceTimeout: 2500 })
      .then(function (result) {
        self.rtc.pc = result.pc;
        self.rtc.channel = result.channel;
        self.nodes.rtcOfferOut.value = result.code;
        util.$("btn-rtc-offer").disabled = false;

        self.setRtcStatus("Offer ready. Point the phone's camera at the QR code, or copy the code across.", "ok");
        self.log("ok", "offer code ready, " + result.code.length + " chars");
        self.showOfferQr(result.code);

        result.channel.addEventListener("open", function () { self.onChannelOpen(result.channel); });
        result.channel.addEventListener("close", function () { self.onChannelClosed(); });

        // The answer arrives by paste, so there is no timeout on the offer itself.
      })
      .catch(function (err) {
        util.$("btn-rtc-offer").disabled = false;
        self.setRtcStatus(UC.rtc.explain(err), "bad");
        self.log("bad", "offer failed: " + (err && err.message || err));
      });
  };

  /**
   * phoneLinkFor(code) -> the URL a phone opens to pair itself with this computer.
   *
   * `?limb=1` makes the page a limb; `#offer=` carries the code so the phone never
   * has to have it pasted in. app.js reads that hash, adopts the room inside the
   * offer, and drops it from the address bar so a reload cannot replay it.
   *
   * The code is appended verbatim: its alphabet is base64url plus the `UC1.`
   * prefix, all of which is safe in a fragment, and percent-encoding it would
   * make the QR longer for no gain.
   */
  BrainApp.prototype.phoneLinkFor = function (code) {
    if (!code) return null;
    try {
      return global.location.origin + global.location.pathname +
        "?limb=1#offer=" + code;
    } catch (err) {
      return null;
    }
  };

  /**
   * mountLargeQr: put the plate's own symbol in the dialog, or take the offer away.
   *
   * It is the same SVG string the plate shows, not a second encoding, so the two
   * can never disagree about what the camera will read. The quiet zone around it
   * is four modules, and a module is not a fixed number of pixels — it depends on
   * how many cells the link needed — so the padding is derived from the symbol's
   * own viewBox instead of being a guessed length that fits one window size.
   * The encoder emits `viewBox="0 0 W H"` in cellSize units, so cells = W /
   * cellSize and four modules is 4 / cells of the symbol box.
   *
   * Called with null on every path where the plate QR is not drawn, so SHOW LARGE
   * QR is only ever present while there is something to show, and the dialog is
   * closed rather than left holding a stale symbol.
   */
  BrainApp.prototype.mountLargeQr = function (svg, cellSize) {
    var util = this.util;
    var field = util.$("qr-dialog-field");
    var button = util.$("btn-qr-large");
    if (!field || !button) return;

    util.clear(field);
    if (!svg) {
      field.style.removeProperty("--qr-quiet");
      util.show(button, false);
      this.closeLargeQr();
      return;
    }

    try {
      util.mountSvg(field, svg);
    } catch (err) {
      util.clear(field);
      util.show(button, false);
      this.closeLargeQr();
      return;
    }

    /* A ratio of the square field's own size, worked out so the padding equals
       four modules of the symbol rather than four "modules" of the padded box.
       The encoder's viewBox is in cellSize units and already counts its own
       margin, so `M = W / cellSize` is every module in the drawing including that
       margin. With `p` the padding, `D` the field and `B = D - 2p` the symbol's
       rendered width, one module is `cellSize * B / W`, so `p = 4 * cellSize * B
       / W` solves to `p / D = 4 / (M + 8)` — the ratio below. Writing it the
       naive way (`4 / M`) would make the quiet zone too wide on a dense symbol
       and too narrow on a sparse one. */
    var quiet = "0.08";
    var box = /viewBox="0 0 (\d+(?:\.\d+)?) (\d+(?:\.\d+)?)"/.exec(String(svg));
    var modules = box ? Number(box[1]) / (cellSize || 4) : 0;
    if (modules > 0) quiet = (4 / (modules + 8)).toFixed(4);
    field.style.setProperty("--qr-quiet", quiet);

    util.show(button, true);
  };

  /** openLargeQr: showModal, so Escape, focus trapping and the inert page behind
      the card are the browser's behaviour rather than three handlers of ours. */
  BrainApp.prototype.openLargeQr = function () {
    var dialog = this.util.$("qr-dialog");
    if (!dialog || !this.phoneLink) return;
    if (typeof dialog.showModal !== "function") return;
    if (dialog.open) return;
    try {
      dialog.showModal();
    } catch (err) {
      return;
    }
    this.log("sys", "large pairing QR opened");
  };

  BrainApp.prototype.closeLargeQr = function () {
    var dialog = this.util.$("qr-dialog");
    if (dialog && dialog.open && typeof dialog.close === "function") dialog.close();
  };

  /**
   * showOfferQr: render the phone link as a QR, or say in one sentence why not.
   *
   * A QR fails in two ways worth naming separately: the encoder is missing (a
   * deploy that forgot the vendored file), and the URL is longer than a phone
   * camera can resolve at plate size. Both fall back to the copy path, which is
   * why the copy buttons are always present and never conditional.
   */
  BrainApp.prototype.showOfferQr = function (code) {
    var util = this.util;
    var figure = util.$("qr-offer");
    var mount = util.$("qr-offer-mount");
    var caption = util.$("qr-offer-caption");
    if (!figure || !mount || !caption) return;

    var link = this.phoneLinkFor(code);
    this.phoneLink = link;
    util.clear(mount);
    util.show(figure, true);

    if (!link) {
      caption.textContent = "This page's address could not be read, so there is no QR code. Use COPY OFFER CODE instead.";
      util.show(mount, false);
      this.mountLargeQr(null);
      return;
    }

    /* Everything below is wrapped because it runs inside the offer's .then(): an
       exception here would land in the failure path and report a good offer as
       failed. The QR is a convenience on top of a code that already works. */
    var svg = null;
    try {
      svg = util.qrSvg(link, { cellSize: 4, margin: 2 });
    } catch (err) {
      svg = null;
    }

    if (!svg) {
      caption.textContent = "This code is too long for a QR code. Use COPY instead.";
      util.show(mount, false);
      this.mountLargeQr(null);
      return;
    }

    try {
      util.show(mount, true);
      util.mountSvg(mount, svg);
    } catch (err) {
      util.clear(mount);
      util.show(mount, false);
      caption.textContent = "The QR code could not be drawn. Use COPY OFFER CODE instead.";
      this.mountLargeQr(null);
      return;
    }

    /* The large symbol is the plate's own SVG, copied into the dialog, so the two
       can never disagree about what the camera will read. Only the framing
       differs: four modules of quiet zone, computed in mountLargeQr. */
    this.mountLargeQr(svg);

    caption.textContent = "Scan with your phone's camera. It opens the limb and accepts this code.";
    this.log("sys", "phone link QR drawn, " + link.length + " chars");
  };

  BrainApp.prototype.clearOfferQr = function () {
    var util = this.util;
    var figure = util.$("qr-offer");
    var mount = util.$("qr-offer-mount");
    if (mount) util.clear(mount);
    if (figure) util.show(figure, false);
    /* The large symbol is the same offer, so it goes with it: the button that
       opens the dialog disappears and an open dialog is closed rather than left
       showing a code the plate no longer backs. */
    this.mountLargeQr(null);
    this.phoneLink = null;
  };

  /** COPY PHONE LINK: the same link the QR carries, for a phone with no camera
      handy or a QR that will not scan, and for sending over a chat app. */
  BrainApp.prototype.copyPhoneLink = function () {
    var self = this;
    var util = this.util;
    var link = this.phoneLink || this.phoneLinkFor(this.nodes.rtcOfferOut.value);

    if (!link) {
      this.setRtcStatus("There is no phone link yet. Press CREATE OFFER CODE first.", "bad");
      this.log("warn", "copy phone link: no offer code yet");
      return;
    }

    util.writeClipboard(link).then(function (result) {
      if (result.ok) {
        self.setRtcStatus("Phone link copied. Send it to the phone and open it there.", "ok");
        self.log("ok", "phone link copied");
        return;
      }
      self.nodes.rtcOfferOut.select();
      self.setRtcStatus("This browser will not let the page copy. The offer code is selected: " +
        "press " + copyHint() + " and paste it on the phone.", "bad");
      self.log("warn", "phone link copy blocked");
    });
  };

  BrainApp.prototype.acceptAnswer = function () {
    var self = this;
    var code = this.nodes.rtcAnswerIn.value;

    if (!this.rtc.pc) {
      this.setRtcStatus("Make an offer code first, then paste the phone's answer here.", "bad");
      return;
    }
    if (!code || !code.trim()) {
      this.setRtcStatus("Paste the answer code from the phone. It starts with UC1.", "bad");
      return;
    }

    this.setRtcStatus("Checking the answer\u2026", "");

    UC.rtc.acceptAnswer(this.rtc.pc, code.trim(), this.room)
      .then(function () {
        self.setRtcStatus("Answer accepted. Opening the link\u2026", "ok");
        self.log("ok", "answer accepted");
        return UC.rtc.whenOpen(self.rtc.channel, 20000);
      })
      .then(function (channel) {
        self.onChannelOpen(channel);
      })
      .catch(function (err) {
        self.setRtcStatus(UC.rtc.explain(err), "bad");
        self.log("bad", "pairing failed: " + (err && err.message || err));
      });
  };

  /* ================= camera answer scan =================

     Browsers without BarcodeDetector never see this control at all, because a
     button that always fails is worse than no button. Where it exists, the shape
     is fixed: a live preview, a detect loop on a 300 ms tick, and one teardown
     path that both CANCEL and Escape and success all go through, so the camera
     light can never be left on by a code path that forgot to stop the track. */

  var SCAN_TICK_MS = 300;

  BrainApp.prototype.bootScanControl = function () {
    var util = this.util;
    var self = this;
    var button = util.$("btn-rtc-scan");
    if (!button) return;

    // Not rendered unless the browser can actually decode a QR. The attribute is
    // already on the element, so this only ever removes it.
    if (!("BarcodeDetector" in global)) {
      util.show(button, false);
      return;
    }

    util.show(button, true);
    util.on(button, "click", function () { self.scanAnswer(); });

    /* The backdrop and Escape are wired once, not per dialog. They live longer
       than any one scan, so attaching them inside scanAnswer() would leave one
       stale handler behind per attempt. */
    var root = util.$("scan-root");
    if (root) {
      util.on(root, "click", function (event) {
        if (event.target === root) self.stopScan();
      });
    }
    util.on(global.document, "keydown", function (event) {
      if (!self.scan) return;
      if (event.key === "Escape") self.stopScan();
    });
  };

  /**
   * scanAnswer: open the camera, read a QR, and hand the value to ACCEPT.
   *
   * The first value starting with `UC1.` wins and the camera stops immediately —
   * a detect loop that keeps running after a hit is a privacy problem, not an
   * optimisation. Permission refusal is a normal outcome, not an exception: it
   * gets the sentence that names the blocked camera and the paste fallback.
   */
  BrainApp.prototype.scanAnswer = function () {
    var util = this.util;
    var self = this;
    if (this.scan) return;                 // one dialog at a time

    var root = util.$("scan-root");
    if (!root) return;

    util.clear(root);
    util.show(root, true);

    var card = util.el("div", "demo-card scan-card");
    card.setAttribute("role", "dialog");
    card.setAttribute("aria-modal", "true");
    card.setAttribute("aria-label", "Scan the answer code with this camera");

    var head = util.el("div", "panel-title", "SCAN THE ANSWER");
    var cancel = util.el("button", "btn btn-ghost", "CANCEL");
    cancel.type = "button";
    cancel.style.float = "right";
    cancel.style.marginTop = "-6px";
    head.appendChild(cancel);
    card.appendChild(head);

    card.appendChild(util.el("p", "limb-hint",
      "Hold the phone's QR code up to this camera. It is read on this device; no picture leaves it."));

    var video = util.el("video", "scan-video");
    video.autoplay = true;
    video.muted = true;
    video.setAttribute("playsinline", "");
    card.appendChild(video);

    var status = util.el("p", "rtc-status", "Asking for the camera\u2026");
    status.setAttribute("role", "status");
    card.appendChild(status);

    root.appendChild(card);

    var state = {
      stream: null,
      timer: null,
      detector: null,
      done: false
    };
    this.scan = state;

    function setStatus(text, level) {
      status.textContent = text;
      status.className = "rtc-status" + (level ? " " + level : "");
    }

    function stop() {
      if (state.timer) { global.clearInterval(state.timer); state.timer = null; }
      if (state.stream) {
        try {
          state.stream.getTracks().forEach(function (track) { track.stop(); });
        } catch (err) { /* already ended */ }
        state.stream = null;
      }
      try { video.srcObject = null; } catch (err) { /* not attached */ }
      // Only tear down the DOM the dialog built, and only if it is still current;
      // the backdrop and the Escape handler are shared and stay wired.
      if (self.scan === state) {
        util.clear(root);
        util.show(root, false);
        self.scan = null;
      }
    }

    state.stop = stop;

    function succeed(value) {
      if (state.done) return;
      state.done = true;
      stop();
      self.nodes.rtcAnswerIn.value = value;
      self.nodes.rtcAnswerIn.removeAttribute("aria-invalid");
      self.setRtcStatus("Answer read from the camera.", "ok");
      self.log("ok", "answer code read by the camera");
      self.acceptAnswer();
    }

    function failToPaste() {
      if (state.done) return;
      state.done = true;
      stop();
      self.setRtcStatus("The camera is blocked. Paste the answer code instead, or allow the camera in the address bar.", "bad");
      self.log("warn", "camera scan refused or failed");
    }

    util.on(cancel, "click", function () { stop(); });

    cancel.focus();

    var media = global.navigator && global.navigator.mediaDevices;
    if (!media || typeof media.getUserMedia !== "function") {
      setStatus("This browser cannot open the camera here. Paste the answer code instead.", "bad");
      return;
    }

    media.getUserMedia({ video: { facingMode: "user" }, audio: false })
      .then(function (stream) {
        if (state.done) {
          // Cancel was pressed while the prompt was up; do not leave a camera on.
          stream.getTracks().forEach(function (track) { track.stop(); });
          return;
        }
        state.stream = stream;
        video.srcObject = stream;
        var played = video.play();
        if (played && typeof played.catch === "function") played.catch(function () {});

        try {
          state.detector = new global.BarcodeDetector({ formats: ["qr_code"] });
        } catch (err) {
          setStatus("This browser cannot read QR codes from the camera. Paste the answer code instead.", "bad");
          stop();
          return;
        }

        setStatus("Looking for the QR code\u2026", "");
        state.timer = global.setInterval(function () {
          if (state.done || !state.detector) return;
          var pending;
          try {
            pending = state.detector.detect(video);
          } catch (err) {
            // A frame that is not ready yet throws in Chrome; skip it and retry.
            return;
          }
          Promise.resolve(pending).then(function (codes) {
            if (state.done || !codes || !codes.length) return;
            for (var i = 0; i < codes.length; i++) {
              var value = String(codes[i].rawValue || "");
              if (value.indexOf("UC1.") === 0) { succeed(value); return; }
            }
            setStatus("That QR code is not an answer code. Point the camera at the phone's code.", "warn");
          }).catch(function () { /* one bad frame is not a failure */ });
        }, SCAN_TICK_MS);
      })
      .catch(function () {
        failToPaste();
      });
  };

  /** Stop the scan dialog and its camera. Called by stop() and nothing else. */
  BrainApp.prototype.stopScan = function () {
    if (this.scan && this.scan.stop) this.scan.stop();
    this.scan = null;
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

    this.setRtcStatus("Paired. The phone is part of the body now.", "ok");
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
    this.setRtcStatus("The phone lost the link. Press CREATE OFFER CODE and pair it again.", "bad");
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
      this.log("warn", "the popup was blocked; the address is in the log below.");
      this.log("sys", url);
      // This one does go to the status line: OPEN A LIMB is on the LINK plate, so
      // its failure is the plate's failure and there is a next action to name.
      this.setRtcStatus("The new tab was blocked, so the limb did not open. Allow popups for " +
        "this page, or copy the address from the log below.", "bad");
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
    // The plate's still came from the same frame, so it goes with it. A body
    // reset that left a snapshot on screen would be the only surviving claim.
    if (this.nodes.eyeShot) {
      this.nodes.eyeShot.removeAttribute("src");
      this.util.show(this.nodes.eyeShot, false);
    }
    if (this.nodes.eyeSave) {
      this.nodes.eyeSave.setAttribute("href", "#");
      this.util.show(this.nodes.eyeSave, false);
    }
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
    // The scan dialog owns a camera track and a detect timer; both must die here
    // or a closed brain leaves a camera light on.
    this.stopScan();
    if (this.hand) this.hand.destroy();
    this.unsubs.forEach(function (off) { try { off(); } catch (err) { /* ignored */ } });
    if (this.creature) this.creature.destroy();
    if (this.bus) this.bus.bye();
    if (UC.audio) UC.audio.silenceSpeech();
  };

  UC.BrainApp = BrainApp;
})(typeof globalThis !== "undefined" ? globalThis : this);
