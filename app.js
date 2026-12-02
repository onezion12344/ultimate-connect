/* ULTIMATE CONNECT — entry point.
   Decides the role from the URL and mounts exactly one app:
     index.html               -> Brain  (the laboratory shell)
     index.html?limb=1#room=AB -> Limb   (the body part, on a phone)
   The role lives in the query and the room in the hash, so window.open can add
   the query without disturbing the hash and the room never reaches a server. */
(function (global) {
  "use strict";

  var UC = (global.UC = global.UC || {});
  var util = UC.util;
  var protocol = UC.protocol;
  var storage = UC.storage;

  function params() {
    try {
      return new global.URLSearchParams(global.location.search);
    } catch (err) {
      return null;
    }
  }

  function hashRoom() {
    var hash = String(global.location.hash || "").replace(/^#/, "");
    if (!hash) return null;
    var pairs = hash.split("&");
    for (var i = 0; i < pairs.length; i++) {
      var bits = pairs[i].split("=");
      if (bits[0] === "room") return protocol.normalizeRoom(bits[1] || "");
    }
    return protocol.normalizeRoom(hash);
  }

  function isLimb() {
    var p = params();
    if (p) {
      var flag = p.get("limb");
      return flag === "1" || flag === "true" || flag === "";
    }
    return /(\?|&)limb=/.test(String(global.location.search || ""));
  }

  function organFromUrl() {
    var p = params();
    var organ = p && p.get("organ");
    return protocol.isOrgan(organ) ? organ : null;
  }

  function fail(message, error) {
    var root = util.$("brain-root") || global.document.body;
    var box = util.el("div", "noscript");
    box.appendChild(util.el("h1", null, "ULTIMATE CONNECT"));
    box.appendChild(util.el("p", null, message));
    if (error) box.appendChild(util.el("p", "mini", String(error && error.message || error)));
    root.appendChild(box);
    util.show(root, true);
    if (global.console) global.console.error("[uc] boot failed", error);
  }

  function bootBrain() {
    var root = util.$("brain-root");
    util.show(root, true);
    if (!UC.BrainApp) throw new Error("js/brain.js did not load");
    var app = new UC.BrainApp({
      root: root,
      storage: storage,
      util: util,
      protocol: protocol,
      room: hashRoom() || storage.get("room", null)
    });
    app.start();
    global.__uc = app;
    return app;
  }

  function bootLimb() {
    var root = util.$("limb-root");
    util.show(root, true);
    if (!UC.LimbApp) throw new Error("js/limb.js did not load");

    var room = hashRoom();
    if (!room) {
      root.appendChild(util.el("div", "noscript",
        "No room code in the link. Open this page from the computer's OPEN A LIMB button, " +
        "or add #room=CODE to the address."));
      return null;
    }

    var app = new UC.LimbApp({
      root: root,
      room: room,
      organ: organFromUrl(),
      storage: storage,
      util: util,
      protocol: protocol,
      standalone: true
    });
    app.start();
    global.__uc = app;
    return app;
  }

  function boot() {
    try {
      if (isLimb()) bootLimb();
      else bootBrain();
    } catch (err) {
      fail("The page could not start. Check the console for the reason.", err);
    }
  }

  UC.app = { boot: boot, isLimb: isLimb, hashRoom: hashRoom };

  util.ready(boot);
})(typeof globalThis !== "undefined" ? globalThis : this);
