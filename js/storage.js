/* ULTIMATE CONNECT — persistence.
   Namespaced, JSON, never throws. When localStorage is unavailable (private mode,
   file:// with restrictions) this degrades to an in-memory map and says so once. */
(function (global) {
  "use strict";

  var UC = (global.UC = global.UC || {});
  var NS = "ultimate-connect:";
  var memory = new Map();
  var broken = false;

  function backend() {
    if (broken) return null;
    try {
      var store = global.localStorage;
      if (!store) { broken = true; return null; }
      var probe = NS + "__probe";
      store.setItem(probe, "1");
      store.removeItem(probe);
      return store;
    } catch (err) {
      broken = true;
      return null;
    }
  }

  function key(name) { return NS + name; }

  function get(name, fallback) {
    var store = backend();
    var raw;
    if (store) {
      try { raw = store.getItem(key(name)); } catch (err) { raw = null; }
    } else if (memory.has(name)) {
      raw = memory.get(name);
    }
    if (raw === null || raw === undefined) return fallback;
    try {
      return JSON.parse(raw);
    } catch (err) {
      return fallback;
    }
  }

  function set(name, value) {
    var raw;
    try {
      raw = JSON.stringify(value);
    } catch (err) {
      return false;
    }
    var store = backend();
    if (store) {
      try {
        store.setItem(key(name), raw);
        return true;
      } catch (err) {
        // Quota or disabled mid-session: fall through to memory so state survives the view.
        memory.set(name, raw);
        return false;
      }
    }
    memory.set(name, raw);
    return false;
  }

  function remove(name) {
    var store = backend();
    memory.delete(name);
    if (!store) return;
    try { store.removeItem(key(name)); } catch (err) { /* ignored */ }
  }

  function available() { return backend() !== null; }

  UC.storage = {
    NS: NS,
    get: get,
    set: set,
    remove: remove,
    available: available,
    isMemoryOnly: function () { return backend() === null; }
  };
})(typeof globalThis !== "undefined" ? globalThis : this);
