/* ULTIMATE CONNECT — sound.
   Everything is synthesised: there are no audio files and no third-party origins.
   One AudioContext, created on the first user gesture (browsers require it), and
   every voice is one-shot nodes that clean themselves up.

   Speech goes through speechSynthesis when a voice exists; when it does not, the
   growl below stands in, so a reflex never fires silently. */
(function (global) {
  "use strict";

  var UC = (global.UC = global.UC || {});

  var ctx = null;
  var master = null;
  var muted = false;
  var lastGrowl = 0;

  function ensure() {
    if (ctx) {
      if (ctx.state === "suspended" && ctx.resume) ctx.resume();
      return ctx;
    }
    var Ctor = global.AudioContext || global.webkitAudioContext;
    if (!Ctor) return null;
    try {
      ctx = new Ctor();
      master = ctx.createGain();
      master.gain.value = 0.55;
      master.connect(ctx.destination);
      return ctx;
    } catch (err) {
      ctx = null;
      return null;
    }
  }

  function unlock() { return !!ensure(); }
  function available() { return !!(global.AudioContext || global.webkitAudioContext); }
  function contextState() { return ctx ? ctx.state : "none"; }

  function setMuted(value) {
    muted = !!value;
    if (master) master.gain.value = muted ? 0 : 0.55;
    return muted;
  }

  function isMuted() { return muted; }

  /* ---------- primitives ---------- */

  function envelope(node, peak, attack, hold, release) {
    var t = ctx.currentTime;
    var gain = node.gain;
    gain.cancelScheduledValues(t);
    gain.setValueAtTime(0.0001, t);
    gain.exponentialRampToValueAtTime(Math.max(0.0001, peak), t + attack);
    gain.setValueAtTime(Math.max(0.0001, peak), t + attack + hold);
    gain.exponentialRampToValueAtTime(0.0001, t + attack + hold + release);
    return t + attack + hold + release;
  }

  function tone(freq, opts) {
    var o = opts || {};
    var c = ensure();
    if (!c || muted) return false;

    var osc = c.createOscillator();
    var gain = c.createGain();
    var duration = o.duration || 0.18;

    osc.type = o.type || "sine";
    osc.frequency.setValueAtTime(freq, c.currentTime);
    if (o.to && isFinite(o.to)) {
      osc.frequency.exponentialRampToValueAtTime(Math.max(20, o.to), c.currentTime + duration);
    }

    var end = envelope(gain, o.gain === undefined ? 0.16 : o.gain, 0.012, 0.02, duration);
    osc.connect(gain);
    gain.connect(master);
    osc.start();
    osc.stop(end + 0.02);
    return true;
  }

  function noiseBuffer(seconds) {
    var c = ensure();
    if (!c) return null;
    var length = Math.floor(c.sampleRate * seconds);
    var buffer = c.createBuffer(1, length, c.sampleRate);
    var data = buffer.getChannelData(0);
    for (var i = 0; i < length; i++) data[i] = Math.random() * 2 - 1;
    return buffer;
  }

  function noise(opts) {
    var o = opts || {};
    var c = ensure();
    if (!c || muted) return false;
    var buffer = noiseBuffer(Math.min(2.5, o.seconds || 0.3));
    if (!buffer) return false;

    var source = c.createBufferSource();
    source.buffer = buffer;

    var filter = c.createBiquadFilter();
    filter.type = o.filter || "bandpass";
    filter.frequency.value = o.freq || 900;
    filter.Q.value = o.q === undefined ? 1.1 : o.q;

    var gain = c.createGain();
    var end = envelope(gain, o.gain === undefined ? 0.22 : o.gain, o.attack || 0.01, 0.02, o.seconds || 0.3);

    source.connect(filter);
    filter.connect(gain);
    gain.connect(master);
    source.start();
    source.stop(end + 0.02);
    return true;
  }

  /* ---------- named voices ---------- */

  function thunder() {
    noise({ seconds: 2.2, filter: "lowpass", freq: 220, q: 0.7, gain: 0.34, attack: 0.06 });
    noise({ seconds: 1.1, filter: "bandpass", freq: 1400, q: 0.6, gain: 0.12, attack: 0.02 });
    tone(52, { type: "sine", gain: 0.3, duration: 1.6, to: 28 });
    return "thunder";
  }

  function growl() {
    var now = Date.now();
    if (now - lastGrowl < 220) return "growl (throttled)";
    lastGrowl = now;
    // Two detuned saws a fifth apart, pushed through a wobbling low-pass.
    var c = ensure();
    if (!c || muted) return "growl (silent)";
    var gain = c.createGain();
    var filter = c.createBiquadFilter();
    filter.type = "lowpass";
    filter.frequency.value = 420;
    filter.Q.value = 6;

    var lfo = c.createOscillator();
    var lfoGain = c.createGain();
    lfo.frequency.value = 17;
    lfoGain.gain.value = 180;
    lfo.connect(lfoGain);
    lfoGain.connect(filter.frequency);

    [74, 111].forEach(function (freq, i) {
      var osc = c.createOscillator();
      osc.type = "sawtooth";
      osc.frequency.value = freq + (i ? 1.6 : 0);
      osc.connect(filter);
      osc.start();
      osc.stop(c.currentTime + 0.85);
    });
    lfo.start();
    lfo.stop(c.currentTime + 0.85);

    filter.connect(gain);
    gain.connect(master);
    envelope(gain, 0.2, 0.05, 0.25, 0.5);
    return "growl";
  }

  function heartbeat() {
    tone(58, { type: "sine", gain: 0.24, duration: 0.16, to: 40 });
    var c = ensure();
    if (c && !muted) {
      global.setTimeout(function () {
        tone(50, { type: "sine", gain: 0.17, duration: 0.2, to: 34 });
      }, 165);
    }
    return "heartbeat";
  }

  function purr() {
    var c = ensure();
    if (!c || muted) return "purr (silent)";
    var osc = c.createOscillator();
    var gain = c.createGain();
    var tremolo = c.createOscillator();
    var tremoloGain = c.createGain();

    osc.type = "triangle";
    osc.frequency.value = 96;
    tremolo.frequency.value = 26;
    tremoloGain.gain.value = 0.1;

    tremolo.connect(tremoloGain);
    tremoloGain.connect(gain.gain);

    osc.connect(gain);
    gain.connect(master);
    envelope(gain, 0.12, 0.1, 0.5, 0.7);
    osc.start();
    tremolo.start();
    osc.stop(c.currentTime + 1.4);
    tremolo.stop(c.currentTime + 1.4);
    return "purr";
  }

  function blip(freq) {
    tone(freq || 880, { type: "square", gain: 0.06, duration: 0.07 });
    return "blip";
  }

  function chord() {
    [392, 494, 587].forEach(function (freq, i) {
      var c = ensure();
      if (!c || muted) return;
      global.setTimeout(function () {
        tone(freq, { type: "sine", gain: 0.1, duration: 0.6 });
      }, i * 70);
    });
    return "chord";
  }

  /* ---------- speech ---------- */

  function canSpeak() {
    return !!(global.speechSynthesis && global.SpeechSynthesisUtterance);
  }

  function speak(text, opts) {
    var o = opts || {};
    if (!canSpeak()) return { ok: false, reason: "no speech voice" };
    try {
      var utterance = new global.SpeechSynthesisUtterance(String(text).slice(0, 220));
      utterance.rate = o.rate === undefined ? 0.94 : o.rate;
      utterance.pitch = o.pitch === undefined ? 0.45 : o.pitch;
      utterance.volume = muted ? 0 : 0.9;
      if (o.voiceName) {
        var voices = global.speechSynthesis.getVoices() || [];
        for (var i = 0; i < voices.length; i++) {
          if (voices[i].name === o.voiceName) { utterance.voice = voices[i]; break; }
        }
      }
      global.speechSynthesis.speak(utterance);
      return { ok: true };
    } catch (err) {
      return { ok: false, reason: "speech failed" };
    }
  }

  function silenceSpeech() {
    if (canSpeak()) {
      try { global.speechSynthesis.cancel(); } catch (err) { /* ignored */ }
    }
  }

  UC.audio = {
    available: available,
    unlock: unlock,
    setMuted: setMuted,
    isMuted: isMuted,
    contextState: contextState,
    tone: tone,
    noise: noise,
    thunder: thunder,
    growl: growl,
    heartbeat: heartbeat,
    purr: purr,
    blip: blip,
    chord: chord,
    canSpeak: canSpeak,
    speak: speak,
    silenceSpeech: silenceSpeech
  };
})(typeof globalThis !== "undefined" ? globalThis : this);
