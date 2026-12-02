/* ULTIMATE CONNECT — DOM and formatting helpers. No state. */
(function (global) {
  "use strict";

  var UC = (global.UC = global.UC || {});

  function qs(selector, root) {
    return (root || global.document).querySelector(selector);
  }

  function qsa(selector, root) {
    return Array.prototype.slice.call((root || global.document).querySelectorAll(selector));
  }

  function el(tag, className, text) {
    var node = global.document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined && text !== null) node.textContent = String(text);
    return node;
  }

  function clear(node) {
    while (node && node.firstChild) node.removeChild(node.firstChild);
    return node;
  }

  function on(node, type, handler, opts) {
    if (!node) return function () {};
    node.addEventListener(type, handler, opts);
    return function () { node.removeEventListener(type, handler, opts); };
  }

  function $(id) { return global.document.getElementById(id); }

  function show(node, visible) {
    if (!node) return;
    if (visible) node.removeAttribute("hidden");
    else node.setAttribute("hidden", "");
  }

  function setText(node, text) {
    if (node) node.textContent = String(text);
  }

  function pad2(n) { return n < 10 ? "0" + n : String(n); }

  function clock(ts) {
    var d = new Date(ts || Date.now());
    return pad2(d.getHours()) + ":" + pad2(d.getMinutes()) + ":" + pad2(d.getSeconds());
  }

  function ago(ts, now) {
    var delta = Math.max(0, (now || Date.now()) - ts);
    if (delta < 1200) return "now";
    if (delta < 60000) return Math.round(delta / 1000) + "s";
    if (delta < 3600000) return Math.round(delta / 60000) + "m";
    return Math.round(delta / 3600000) + "h";
  }

  function bytes(n) {
    if (!isFinite(n) || n < 0) return "?";
    if (n < 1024) return n + " B";
    if (n < 1024 * 1024) return (n / 1024).toFixed(n < 10240 ? 2 : 1) + " KB";
    if (n < 1024 * 1024 * 1024) return (n / (1024 * 1024)).toFixed(1) + " MB";
    return (n / (1024 * 1024 * 1024)).toFixed(2) + " GB";
  }

  function pct(part, total) {
    if (!total) return 0;
    var value = (part / total) * 100;
    if (!isFinite(value)) return 0;
    return Math.max(0, Math.min(100, value));
  }

  /** First line, trimmed, clipped for a log or a transfer row. */
  function clip(text, max) {
    var limit = max || 42;
    var single = String(text == null ? "" : text).replace(/\s+/g, " ").trim();
    if (single.length <= limit) return single;
    return single.slice(0, Math.max(0, limit - 1)) + "\u2026";
  }

  function truncate(text, max) {
    var limit = max || 120;
    var str = String(text == null ? "" : text);
    if (str.length <= limit) return str;
    return str.slice(0, limit) + "\u2026 (" + str.length + " chars)";
  }

  function safeHost(url) {
    try {
      return new global.URL(url).host || url;
    } catch (err) {
      return clip(url, 30);
    }
  }

  function nowIso() { return new Date().toISOString(); }

  function debounce(fn, ms) {
    var timer = null;
    return function () {
      var args = arguments;
      var self = this;
      if (timer) global.clearTimeout(timer);
      timer = global.setTimeout(function () { fn.apply(self, args); }, ms);
    };
  }

  function prefersReducedMotion() {
    try {
      return !!(global.matchMedia && global.matchMedia("(prefers-reduced-motion: reduce)").matches);
    } catch (err) {
      return false;
    }
  }

  function clamp(v, lo, hi) {
    if (!isFinite(v)) return lo;
    return Math.max(lo, Math.min(hi, v));
  }

  function ready(fn) {
    if (global.document && global.document.readyState !== "loading") {
      global.setTimeout(fn, 0);
      return;
    }
    if (global.document) global.document.addEventListener("DOMContentLoaded", fn, { once: true });
    else global.setTimeout(fn, 0);
  }

  /** Clipboard write with an explicit outcome instead of a silent catch. */
  function writeClipboard(text) {
    return new Promise(function (resolve) {
      var clip = global.navigator && global.navigator.clipboard;
      if (!clip || typeof clip.writeText !== "function") {
        resolve({ ok: false, reason: "no clipboard api" });
        return;
      }
      var result;
      try {
        result = clip.writeText(text);
      } catch (err) {
        resolve({ ok: false, reason: "blocked" });
        return;
      }
      if (!result || typeof result.then !== "function") {
        resolve({ ok: true });
        return;
      }
      result.then(
        function () { resolve({ ok: true }); },
        function (err) {
          resolve({ ok: false, reason: (err && err.name) || "blocked" });
        }
      );
    });
  }

  UC.util = {
    qs: qs, qsa: qsa, el: el, clear: clear, on: on, $: $,
    show: show, setText: setText,
    clock: clock, ago: ago, bytes: bytes, pct: pct,
    clip: clip, truncate: truncate, safeHost: safeHost, nowIso: nowIso,
    debounce: debounce, clamp: clamp, ready: ready,
    prefersReducedMotion: prefersReducedMotion,
    writeClipboard: writeClipboard
  };
})(typeof globalThis !== "undefined" ? globalThis : this);
