/* ULTIMATE CONNECT — reflex engine.
   evaluate() is a pure function: rules in, events in, actions out. It does not
   touch the clock (the caller passes `now`), does not mutate `state`, and does
   not know what an action does. That is why the table below is data and why the
   tests can assert on it without a browser.

     evaluate(rules, event, state) -> [{ ruleId, action, payload }]

   rules  : [{ id, label, enabled, trigger:{kind, op, value}, action:{kind, payload},
               cooldownMs, when? }]
   event  : { kind, value, now }
   state  : { lastFired: { ruleId: timestamp }, organCount } */
(function (global) {
  "use strict";

  var UC = (global.UC = global.UC || {});

  var OPS = ["gt", "lt", "absGt", "eq", "every", "any"];
  var TRIGGER_KINDS = ["sound", "tilt", "dark", "shake", "button"];
  var ACTION_KINDS = ["roar", "purr", "laugh", "flash", "vibrate", "arm", "glow", "speak", "pulse"];

  /* ---------- built-in rules ----------
     Threshold values are the brief's: 0.35 mic peak, 18 deg tilt, 0.22 brightness,
     14 shake. Heartbeat has no threshold; it fires on a timer while organs exist. */

  var BUILTINS = [
    {
      id: "startle",
      label: "Startle",
      enabled: true,
      trigger: { kind: "sound", op: "gt", value: 0.35 },
      action: { kind: "roar", payload: { text: "GRAAH" } },
      cooldownMs: 4000,
      builtin: true
    },
    {
      id: "reach",
      label: "Reach",
      enabled: true,
      trigger: { kind: "tilt", op: "absGt", value: 18 },
      action: { kind: "arm", payload: { side: "auto" } },
      cooldownMs: 900,
      builtin: true
    },
    {
      id: "glow",
      label: "Glow in the dark",
      enabled: true,
      trigger: { kind: "dark", op: "lt", value: 0.22 },
      action: { kind: "glow", payload: {} },
      cooldownMs: 5000,
      builtin: true
    },
    {
      id: "laugh",
      label: "Laugh when shaken",
      enabled: true,
      trigger: { kind: "shake", op: "gt", value: 14 },
      action: { kind: "laugh", payload: { text: "It's alive!" } },
      cooldownMs: 3000,
      builtin: true
    },
    {
      id: "heartbeat",
      label: "Heartbeat",
      enabled: true,
      trigger: { kind: "timer", op: "every", value: 6000 },
      action: { kind: "pulse", payload: { pattern: [90, 60, 160] } },
      cooldownMs: 6000,
      when: "hasOrgans",
      builtin: true
    }
  ];

  function cloneRules(rules) {
    return rules.map(function (rule) {
      return {
        id: rule.id,
        label: rule.label,
        enabled: rule.enabled !== false,
        trigger: { kind: rule.trigger.kind, op: rule.trigger.op, value: rule.trigger.value },
        action: { kind: rule.action.kind, payload: shallow(rule.action.payload) },
        cooldownMs: typeof rule.cooldownMs === "number" ? rule.cooldownMs : 0,
        when: rule.when,
        builtin: !!rule.builtin
      };
    });
  }

  function shallow(obj) {
    var out = {};
    if (!obj || typeof obj !== "object") return out;
    for (var key in obj) {
      if (Object.prototype.hasOwnProperty.call(obj, key)) out[key] = obj[key];
    }
    return out;
  }

  function builtins() { return cloneRules(BUILTINS); }

  /* ---------- matching ---------- */

  function matches(trigger, event) {
    if (!trigger || !event) return false;
    if (trigger.kind !== event.kind) return false;

    var value = typeof event.value === "number" && isFinite(event.value) ? event.value : 0;
    var target = typeof trigger.value === "number" ? trigger.value : 0;

    switch (trigger.op) {
      case "gt": return value > target;
      case "lt": return value < target;
      case "absGt": return Math.abs(value) > target;
      case "eq": return value === target;
      case "every": return true;             // cadence is enforced by the cooldown
      case "any": return true;
      default: return false;
    }
  }

  function gatedBy(when, state) {
    if (!when) return true;
    if (when === "hasOrgans") return (state.organCount || 0) > 0;
    if (when === "noOrgans") return (state.organCount || 0) === 0;
    return true;
  }

  function cooling(rule, state, now) {
    var cooldown = typeof rule.cooldownMs === "number" ? rule.cooldownMs : 0;
    if (cooldown <= 0) return false;
    var last = state.lastFired && state.lastFired[rule.id];
    if (typeof last !== "number") return false;
    return now - last < cooldown;
  }

  function resolvePayload(action, event) {
    var payload = shallow(action.payload);
    if (payload.side === "auto") {
      var value = typeof event.value === "number" ? event.value : 0;
      payload.side = value >= 0 ? "right" : "left";
    }
    return payload;
  }

  /**
   * Evaluate every enabled rule against one event.
   * Returns the actions to perform; the caller stamps lastFired for each.
   */
  function evaluate(rules, event, state) {
    var out = [];
    if (!Array.isArray(rules) || !event) return out;
    var now = typeof event.now === "number" ? event.now : Date.now();
    var safeState = state || { lastFired: {}, organCount: 0 };

    for (var i = 0; i < rules.length; i++) {
      var rule = rules[i];
      if (!rule || rule.enabled === false) continue;
      if (!matches(rule.trigger, event)) continue;
      if (!gatedBy(rule.when, safeState)) continue;
      if (cooling(rule, safeState, now)) continue;

      out.push({
        ruleId: rule.id,
        action: rule.action.kind,
        payload: resolvePayload(rule.action, event)
      });
    }
    return out;
  }

  /** Record firings. Returns a NEW state; the input is never mutated. */
  function record(state, fired, now) {
    var lastFired = {};
    var previous = (state && state.lastFired) || {};
    for (var key in previous) {
      if (Object.prototype.hasOwnProperty.call(previous, key)) lastFired[key] = previous[key];
    }
    var stamp = typeof now === "number" ? now : Date.now();
    for (var i = 0; i < fired.length; i++) lastFired[fired[i].ruleId] = stamp;
    return {
      lastFired: lastFired,
      organCount: (state && state.organCount) || 0
    };
  }

  /* ---------- custom rules ---------- */

  var THRESHOLD_HINTS = {
    sound: "mic peak",
    tilt: "degrees",
    dark: "brightness",
    shake: "shake energy",
    button: "always"
  };

  var OP_FOR = { sound: "gt", tilt: "absGt", dark: "lt", shake: "gt", button: "any" };

  /**
   * Build a custom rule from form values.
   * trigger: sound|tilt|dark|shake|button   action: roar|purr|laugh|flash|vibrate
   * threshold 0..1 is scaled per trigger so the slider means something.
   */
  function customRule(input, index) {
    var trigger = TRIGGER_KINDS.indexOf(input.trigger) !== -1 ? input.trigger : "sound";
    var action = ["roar", "purr", "laugh", "flash", "vibrate"].indexOf(input.action) !== -1
      ? input.action : "roar";
    var raw = typeof input.threshold === "number" ? input.threshold : 0.35;
    var value = scaleThreshold(trigger, raw);

    var payload = {};
    if (action === "laugh") payload.text = "It's alive!";
    if (action === "roar") payload.text = "HRAA";
    if (action === "purr") payload.text = "purr";

    return {
      id: "custom-" + (index === undefined ? Date.now().toString(36) : index),
      label: labelFor(trigger, action, value),
      enabled: true,
      trigger: { kind: trigger, op: OP_FOR[trigger], value: value },
      action: { kind: action, payload: payload },
      cooldownMs: 1500,
      custom: true,
      thresholdRaw: raw
    };
  }

  function scaleThreshold(trigger, raw) {
    var unit = Math.max(0, Math.min(1, raw));
    if (trigger === "tilt") return Math.round(unit * 45);          // 0..45 degrees
    if (trigger === "shake") return Math.round(unit * 40);         // 0..40 energy
    if (trigger === "button") return 0;
    return Math.round(unit * 100) / 100;                           // 0..1 unit signals
  }

  function labelFor(trigger, action, value) {
    var when = trigger === "button" ? "on button"
      : "when " + trigger + " > " + value;
    return when + " \u2192 " + action;
  }

  /* ---------- validation of stored rules ---------- */

  function isValidRule(rule) {
    if (!rule || typeof rule !== "object") return false;
    if (typeof rule.id !== "string" || !rule.id) return false;
    if (!rule.trigger || TRIGGER_KINDS.indexOf(rule.trigger.kind) === -1) return false;
    if (OPS.indexOf(rule.trigger.op) === -1) return false;
    if (typeof rule.trigger.value !== "number" || !isFinite(rule.trigger.value)) return false;
    if (!rule.action || ACTION_KINDS.indexOf(rule.action.kind) === -1) return false;
    if (rule.cooldownMs !== undefined && (typeof rule.cooldownMs !== "number" || rule.cooldownMs < 0)) {
      return false;
    }
    return true;
  }

  /** Merge stored state onto the built-ins so a new built-in still appears. */
  function restore(stored, customs) {
    var list = builtins();
    if (Array.isArray(stored)) {
      list.forEach(function (rule) {
        for (var i = 0; i < stored.length; i++) {
          if (stored[i] && stored[i].id === rule.id) {
            rule.enabled = stored[i].enabled !== false;
            break;
          }
        }
      });
    }
    if (Array.isArray(customs)) {
      customs.forEach(function (rule) {
        if (isValidRule(rule)) list.push(rule);
      });
    }
    return list;
  }

  /** A compact on/off snapshot for persistence. */
  function snapshot(rules) {
    return {
      toggles: rules.map(function (r) { return { id: r.id, enabled: r.enabled !== false }; }),
      customs: rules.filter(function (r) { return r.custom && isValidRule(r); })
    };
  }

  UC.reflexes = {
    OPS: OPS,
    TRIGGER_KINDS: TRIGGER_KINDS,
    ACTION_KINDS: ACTION_KINDS,
    THRESHOLD_HINTS: THRESHOLD_HINTS,
    builtins: builtins,
    evaluate: evaluate,
    record: record,
    matches: matches,
    customRule: customRule,
    scaleThreshold: scaleThreshold,
    isValidRule: isValidRule,
    restore: restore,
    snapshot: snapshot,
    cloneRules: cloneRules
  };
})(typeof globalThis !== "undefined" ? globalThis : this);
