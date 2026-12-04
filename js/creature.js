/* ULTIMATE CONNECT — the creature.
   Owns the SVG in index.html. It exposes verbs (graft, ungraft, strike, awake,
   jolt, flash, glow, reach, roar, armsUp, breathe) and keeps a small state object
   so the rest of the app never reaches into the DOM directly. Every visual verb
   has a reduced-motion path: state changes still happen, animation is skipped. */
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
  var CLASS_STRIKE = "is-strike";
  var CLASS_AWAKE = "is-awake";
  var STRIKE_MS = 600;

  function Creature(root) {
    this.root = root || (global.document && global.document.getElementById("creature"));
    this.body = this.root && this.root.querySelector(".body");
    this.head = this.root && this.root.querySelector(".head");
    this.aura = this.root && this.root.querySelector("#aura");
    this.pupils = this.root ? Array.prototype.slice.call(this.root.querySelectorAll(".pupil")) : [];
    this.slots = {};
    this.timers = {};
    this.awakeState = false;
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

  /**
   * The strike: the two coils arc onto the electrodes. One 600 ms pulse of
   * `is-strike`, which the stylesheet turns into a flicker plus a drawn arc.
   *
   * Under reduced motion the same class is held for 900 ms instead of pulsing:
   * the stylesheet draws the arcs statically, and a static line that vanishes in
   * a quarter of a second reports nothing. Longer, still, unmoving.
   */
  Creature.prototype.strike = function () {
    if (this.reduced) this._hold(CLASS_STRIKE, 900);
    else this._pulse(CLASS_STRIKE, STRIKE_MS);
    return this;
  };

  /**
   * Awake is a held state, not an event: it opens the eyelids, starts the
   * glowing pupils and lets the chest breathe. `awake(false)` is the disconnect
   * path and leaves the body still and closed, which is where it starts.
   *
   * Only `is-awake` moves. The `breath` class stays for the life of the element
   * because the stylesheet gates the animation on `.breath.is-awake`, so the
   * ambient tick and the awake condition cannot get out of step.
   */
  Creature.prototype.awake = function (on) {
    if (!this.root) return this;
    if (on === false) {
      this.root.classList.remove(CLASS_AWAKE);
      this.awakeState = false;
    } else {
      this.root.classList.add(CLASS_AWAKE);
      this.awakeState = true;
    }
    return this;
  };

  Creature.prototype.isAwake = function () { return this.awakeState === true; };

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

  /** Reset every transient state. Used by RESET BODY and before IT'S ALIVE.
   *  `is-awake` is not transient: it is the body's condition, and only awake(false)
   *  or resetBody() takes it away. */
  Creature.prototype.settle = function () {
    [CLASS_JOLT, CLASS_FLASH, CLASS_GLOW, CLASS_ROAR, CLASS_LEFT, CLASS_RIGHT, CLASS_UP,
      CLASS_STRIKE]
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
