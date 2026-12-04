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
      else { bootBrain(); enhancePairingUX(); }
    } catch (err) {
      fail("The page could not start. Check the console for the reason.", err);
    }
  }

  /* enhancePairingUX — adds focus recovery and aria-invalid feedback to the two
     code inputs on the brain side.  Operates purely through the existing DOM;
     does not call any BrainApp method and does not duplicate any existing control.

     The brain's click handlers run in the bubble phase.  These listeners are
     registered in the capture phase so they fire first and can redirect focus
     before the brain produces its status message. */
  function enhancePairingUX() {
    var doc = global.document;

    var answerIn = doc.getElementById("rtc-answer-in");
    var acceptBtn = doc.getElementById("btn-rtc-accept");
    var offerOut = doc.getElementById("rtc-offer-out");

    if (acceptBtn && answerIn) {
      /* When the user clicks ACCEPT ANSWER with an empty textarea, move focus
         to the textarea and mark it invalid so the screen reader announces the
         problem.  The brain's own handler will then set the status text which
         the aria-live region (role=status aria-live=assertive) will read out. */
      acceptBtn.addEventListener("click", function () {
        var empty = !answerIn.value || !answerIn.value.trim();
        if (empty) {
          answerIn.setAttribute("aria-invalid", "true");
          answerIn.focus();
        } else {
          answerIn.removeAttribute("aria-invalid");
        }
      }, true /* capture */);

      /* Clear aria-invalid as soon as the user starts typing a code. */
      answerIn.addEventListener("input", function () {
        answerIn.removeAttribute("aria-invalid");
      });
    }

    /* When the offer code textarea receives a value (the brain populates it
       after ICE gathering), announce via aria-describedby that it is ready.
       A MutationObserver on the textarea value would not fire; instead watch
       for the status node changing to "ok" and update the offer textarea's
       aria-label accordingly so the new state is surfaced on the next focus. */
    var rtcStatus = doc.getElementById("rtc-status");
    if (rtcStatus && offerOut) {
      var observer = new global.MutationObserver(function () {
        var ready = rtcStatus.classList.contains("ok");
        if (ready && offerOut.value) {
          offerOut.setAttribute("aria-label",
            "Offer code ready — copy this and paste it on the phone");
        } else if (!offerOut.value) {
          offerOut.setAttribute("aria-label",
            "Offer code — copy this and paste it on the phone");
        }
      });
      observer.observe(rtcStatus, { childList: true, characterData: true,
                                    subtree: true, attributes: true });
    }
  }

  UC.app = { boot: boot, isLimb: isLimb, hashRoom: hashRoom };

  util.ready(boot);
})(typeof globalThis !== "undefined" ? globalThis : this);
