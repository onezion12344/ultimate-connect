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

  /**
   * The room, from the hash, or null.
   *
   * Two shapes are legal: `#room=ABCD` (what the app writes) and the legacy bare
   * `#ABCD`. What is NOT legal is reading a hash that carries some other key as
   * a room code — the QR link is `?limb=1#offer=UC1.…`, and `normalizeRoom` on
   * that string used to produce "OFFE", which then became a real room the phone
   * shouted into forever. Only `room=` sets the room; anything else is not a room.
   */
  function hashRoom() {
    var hash = String(global.location.hash || "").replace(/^#/, "");
    if (!hash) return null;
    var pairs = hash.split("&");
    for (var i = 0; i < pairs.length; i++) {
      var eq = pairs[i].indexOf("=");
      if (eq === -1) continue;
      if (pairs[i].slice(0, eq) === "room") {
        return protocol.normalizeRoom(pairs[i].slice(eq + 1) || "");
      }
    }
    if (hash.indexOf("=") !== -1) return null;
    return protocol.normalizeRoom(hash);
  }

  /** The pairing offer carried in the link, or null. Set by the QR code. */
  function hashOffer() {
    var hash = String(global.location.hash || "").replace(/^#/, "");
    if (!hash) return null;
    var pairs = hash.split("&");
    for (var i = 0; i < pairs.length; i++) {
      var eq = pairs[i].indexOf("=");
      if (eq === -1) continue;
      if (pairs[i].slice(0, eq) !== "offer") continue;
      var code = pairs[i].slice(eq + 1);
      return code && code.indexOf("UC1.") === 0 ? code : null;
    }
    return null;
  }

  /**
   * The room inside an offer code, if the code decodes. Used to start the limb's
   * BroadcastChannel on the right room immediately, so a phone that scanned the
   * QR also works same-browser. It is only a hint: limb.js adopts the authoritative
   * room from the offer when it is accepted.
   */
  function roomFromOffer(code) {
    if (!code || !UC.rtc) return null;
    var decoded = UC.rtc.decodeCode(code);
    return decoded.ok ? decoded.payload.room : null;
  }

  /**
   * Drop `offer=` from the address bar, keeping anything else in the hash.
   * An offer is spent the moment it is used: a reload that replayed it would
   * start a second, dead handshake against a peer that has already answered.
   */
  function clearOfferHash() {
    try {
      if (!global.history || !global.history.replaceState) return;
      var pairs = String(global.location.hash || "").replace(/^#/, "").split("&");
      var keep = [];
      for (var i = 0; i < pairs.length; i++) {
        var eq = pairs[i].indexOf("=");
        if (eq === -1) { if (pairs[i]) keep.push(pairs[i]); continue; }
        if (pairs[i].slice(0, eq) === "offer") continue;
        keep.push(pairs[i]);
      }
      var hash = keep.length ? "#" + keep.join("&") : "";
      global.history.replaceState(null, "",
        global.location.pathname + global.location.search + hash);
    } catch (err) { /* file:// in some browsers refuses; the offer is still used */ }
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

    var offer = hashOffer();
    var room = hashRoom();

    // An offer link (`?limb=1#offer=UC1.…`) names no room, because the offer
    // carries its own. The limb starts on a placeholder room and adopts the real
    // one the moment the offer is accepted — which is also what lets a phone pair
    // from any starting state, including a stale room in its own URL.
    if (!room && !offer) {
      root.appendChild(util.el("div", "noscript",
        "This link has no room code, so the phone does not know which computer to " +
        "call. On the computer, open LINK and scan the QR code, or press CREATE " +
        "OFFER CODE and copy the code across."));
      return null;
    }

    var app = new UC.LimbApp({
      root: root,
      room: room || roomFromOffer(offer) || UC.protocol.roomCode(),
      organ: organFromUrl(),
      offer: offer,
      storage: storage,
      util: util,
      protocol: protocol,
      standalone: true
    });
    app.start();
    // The offer is spent once start() has read it, so it must not survive in the
    // address bar for a reload to replay against a peer that already answered.
    if (offer) clearOfferHash();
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

  UC.app = { boot: boot, isLimb: isLimb, hashRoom: hashRoom, hashOffer: hashOffer };

  util.ready(boot);
})(typeof globalThis !== "undefined" ? globalThis : this);
