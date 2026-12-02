/* ULTIMATE CONNECT — the creature.
   Owns the SVG in index.html. It exposes verbs (graft, ungraft, jolt, flash,
   glow, reach, roar, armsUp, breathe) and keeps a small state object so the rest
   of the app never reaches into the DOM directly. Every visual verb has a
   reduced-motion path: state changes still happen, animation is skipped. */
(function (global) {
  "use strict";

  var UC = (global.UC = global.UC || {});

  var CLASS_JOLT = "is-jolt";
  var CLASS_FLASH = "is-flash";
  var CLASS_GLOW = "is-glow";
  var CLASS_ROAR = "is-roar";
  var CLASS_LEFT = "is-reach-left";
  var CLASS_RIGHT = "is-reach-right";
  var CLASS_UP = "is-arms-up";

  function Creature(root) {
    this.root = root || (global.document && global.document.getElementById("creature"));
    this.body = this.root && this.root.querySelector(".body");
    this.head = this.root && this.root.querySelector(".head");
    this.aura = this.root && this.root.querySelector("#aura");
    this.pupils = this.root ? Array.prototype.slice.call(this.root.querySelectorAll(".pupil")) : [];
    this.slots = {};
    this.timers = {};
    this.reduced = UC.util && UC.util.prefersReducedMotion ? UC.util.prefersReducedMotion() : false;

    if (this.root) {
      this.root.classList.add("breath");
      var nodes = this.root.querySelectorAll(".slot");
      for (var i = 0; i < nodes.length; i++) {
        this.slots[nodes[i].getAttribute("data-slot")] = nodes[i];
      }
    }
  }

  Creature.prototype._pulse = function (className, ms) {
    var self = this;
    if (!this.root) return;
    if (this.reduced) {
      // Still show the state, briefly, without motion.
      this.root.classList.add(className);
      if (this.timers[className]) global.clearTimeout(this.timers[className]);
      this.timers[className] = global.setTimeout(function () {
        self.root.classList.remove(className);
      }, Math.min(ms, 260));
      return;
    }
    this.root.classList.remove(className);
    // Force a reflow so the animation restarts when fired twice quickly.
    void this.root.getBoundingClientRect();
    this.root.classList.add(className);
    if (this.timers[className]) global.clearTimeout(this.timers[className]);
    this.timers[className] = global.setTimeout(function () {
      self.root.classList.remove(className);
    }, ms);
  };

  Creature.prototype._hold = function (className, ms) {
    var self = this;
    if (!this.root) return;
    this.root.classList.add(className);
    if (this.timers[className]) global.clearTimeout(this.timers[className]);
    if (!ms) return;
    this.timers[className] = global.setTimeout(function () {
      self.root.classList.remove(className);
    }, ms);
  };

  Creature.prototype._release = function (className) {
    if (!this.root) return;
    if (this.timers[className]) { global.clearTimeout(this.timers[className]); delete this.timers[className]; }
    this.root.classList.remove(className);
  };

  /* ---------- assembly ---------- */

  /**
   * Mark organ slots. `live` are attached limbs; `remembered` are organs restored
   * from memory with no limb behind them yet.
   */
  Creature.prototype.graft = function (live, remembered) {
    var liveSet = {};
    var memSet = {};
    (live || []).forEach(function (organ) { liveSet[organ] = true; });
    (remembered || []).forEach(function (organ) { memSet[organ] = true; });

    for (var organ in this.slots) {
      if (!Object.prototype.hasOwnProperty.call(this.slots, organ)) continue;
      var node = this.slots[organ];
      node.classList.remove("attached", "remembered");
      if (liveSet[organ]) node.classList.add("attached");
      else if (memSet[organ]) node.classList.add("remembered");
    }
    return this;
  };

  Creature.prototype.ungraft = function () {
    for (var organ in this.slots) {
      if (Object.prototype.hasOwnProperty.call(this.slots, organ)) {
        this.slots[organ].classList.remove("attached", "remembered");
      }
    }
    return this;
  };

  /* ---------- verbs ---------- */

  Creature.prototype.jolt = function () { this._pulse(CLASS_JOLT, 300); return this; };

  Creature.prototype.flash = function (ms) {
    this._pulse(CLASS_FLASH, ms || 140);
    return this;
  };

  Creature.prototype.glow = function (ms) {
    this._hold(CLASS_GLOW, ms || 2600);
    return this;
  };

  Creature.prototype.unGlow = function () { this._release(CLASS_GLOW); return this; };

  Creature.prototype.roar = function () {
    this._pulse(CLASS_ROAR, 720);
    return this;
  };

  Creature.prototype.reach = function (side) {
    var className = side === "left" ? CLASS_LEFT : CLASS_RIGHT;
    this._release(side === "left" ? CLASS_RIGHT : CLASS_LEFT);
    this._hold(className, 2200);
    return this;
  };

  Creature.prototype.armsUp = function (ms) {
    this._hold(CLASS_UP, ms || 1800);
    return this;
  };

  Creature.prototype.armsDown = function () { this._release(CLASS_UP); return this; };

  Creature.prototype.breathe = function (on) {
    if (!this.root) return this;
    if (on === false) this.root.classList.remove("breath");
    else this.root.classList.add("breath");
    return this;
  };

  Creature.prototype.setReduced = function (value) {
    this.reduced = !!value;
    return this;
  };

  /** Reset every transient state. Used by RESET BODY and before IT'S ALIVE. */
  Creature.prototype.settle = function () {
    [CLASS_JOLT, CLASS_FLASH, CLASS_GLOW, CLASS_ROAR, CLASS_LEFT, CLASS_RIGHT, CLASS_UP]
      .forEach(this._release.bind(this));
    return this;
  };

  Creature.prototype.destroy = function () {
    for (var key in this.timers) {
      if (Object.prototype.hasOwnProperty.call(this.timers, key)) global.clearTimeout(this.timers[key]);
    }
    this.timers = {};
    return this;
  };

  UC.Creature = Creature;
})(typeof globalThis !== "undefined" ? globalThis : this);
