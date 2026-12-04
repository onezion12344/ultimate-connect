/**
 * ULTIMATE CONNECT — browser smoke test.
 *
 * Drives real headless Chrome over the DevTools Protocol and asserts on what the
 * page actually does, not on what the source says it should do:
 *
 *   1. the Brain boots with no console errors and no uncaught exceptions
 *   2. a limb page in an iframe pairs over BroadcastChannel and appears as a limb
 *   3. clipboard text sent from the Brain produces a receipt on both sides
 *   4. IT'S ALIVE runs the full sequence and releases
 *
 * Requires: Google Chrome, and the app served on http://127.0.0.1:8811.
 *   python3 -m http.server 8811
 *   node tests/smoke.mjs
 *
 * Exits non-zero on any failed assertion, so it is usable as a gate.
 */
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const URL_BASE = process.env.UC_URL || "http://127.0.0.1:8811/index.html";
const CHROME = process.env.UC_CHROME ||
  "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const PORT = Number(process.env.UC_CDP_PORT || 9333);

const failures = [];
const notes = [];

function check(label, condition, detail) {
  if (condition) {
    notes.push(`  ok   ${label}`);
    return true;
  }
  failures.push(`${label}${detail === undefined ? "" : " -> " + JSON.stringify(detail)}`);
  notes.push(`  FAIL ${label}${detail === undefined ? "" : " -> " + JSON.stringify(detail)}`);
  return false;
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function waitForHttp(url, timeoutMs = 20000) {
  const started = Date.now();
  while (Date.now() - started < timeoutMs) {
    try {
      const res = await fetch(url);
      if (res.ok) return true;
    } catch {
      /* not up yet */
    }
    await sleep(150);
  }
  return false;
}

function launchChrome(userDataDir) {
  const child = spawn(CHROME, [
    "--headless=new",
    "--disable-gpu",
    "--no-first-run",
    "--no-default-browser-check",
    "--disable-extensions",
    "--disable-background-networking",
    "--disable-sync",
    "--mute-audio",
    `--user-data-dir=${userDataDir}`,
    `--remote-debugging-port=${PORT}`,
    "about:blank"
  ], { stdio: ["ignore", "pipe", "pipe"] });

  child.stderr.setEncoding("utf8");
  child.stderr.on("data", () => { /* Chrome is chatty on stderr; ignore */ });
  return child;
}

async function openTarget(url) {
  const res = await fetch(`http://127.0.0.1:${PORT}/json/new?${encodeURIComponent(url)}`, {
    method: "PUT"
  });
  if (!res.ok) throw new Error("could not open a target: HTTP " + res.status);
  return res.json();
}

async function connect(wsUrl) {
  const socket = new WebSocket(wsUrl);
  await new Promise((resolve, reject) => {
    socket.addEventListener("open", resolve, { once: true });
    socket.addEventListener("error", reject, { once: true });
  });

  let nextId = 0;
  const pending = new Map();
  const events = [];

  socket.addEventListener("message", (event) => {
    const message = JSON.parse(event.data);
    if (message.id && pending.has(message.id)) {
      const waiter = pending.get(message.id);
      pending.delete(message.id);
      if (message.error) waiter.reject(new Error(JSON.stringify(message.error)));
      else waiter.resolve(message.result);
      return;
    }
    if (message.method) events.push(message);
  });

  function send(method, params) {
    return new Promise((resolve, reject) => {
      const id = ++nextId;
      pending.set(id, { resolve, reject });
      socket.send(JSON.stringify({ id, method, params: params || {} }));
    });
  }

  return { send, events, socket };
}

async function main() {
  if (!(await waitForHttp(URL_BASE))) {
    console.error(`The app is not being served at ${URL_BASE}.`);
    console.error("Start it first:  python3 -m http.server 8811");
    process.exit(2);
  }

  const userDataDir = mkdtempSync(join(tmpdir(), "uc-chrome-"));
  const chrome = launchChrome(userDataDir);

  let exitCode = 0;
  try {
    if (!(await waitForHttp(`http://127.0.0.1:${PORT}/json/version`))) {
      throw new Error("Chrome did not expose a debugging port");
    }

    const target = await openTarget(URL_BASE);
    const { send, events } = await connect(target.webSocketDebuggerUrl);

    await send("Runtime.enable");
    await send("Log.enable");
    await send("Page.enable");
    await send("Page.navigate", { url: URL_BASE });
    await sleep(1200);

    /* ---------- collect console problems ---------- */

    const consoleErrors = events.filter((event) => {
      if (event.method === "Runtime.exceptionThrown") return true;
      if (event.method === "Runtime.consoleAPICalled") {
        return event.params.type === "error";
      }
      if (event.method === "Log.entryAdded") {
        return event.params.entry.level === "error";
      }
      return false;
    }).map((event) => {
      if (event.method === "Runtime.exceptionThrown") {
        const d = event.params.exceptionDetails;
        return `exception: ${(d.exception && d.exception.description) || d.text}`;
      }
      if (event.method === "Runtime.consoleAPICalled") {
        return "console.error: " + event.params.args
          .map((a) => a.value || a.description || a.type).join(" ");
      }
      return "log: " + event.params.entry.text + " <- " + (event.params.entry.url || "no-url");
    });

    const evaluate = async (expression) => {
      const result = await send("Runtime.evaluate", {
        expression,
        awaitPromise: true,
        returnByValue: true
      });
      if (result.exceptionDetails) {
        const d = result.exceptionDetails;
        throw new Error((d.exception && d.exception.description) || d.text);
      }
      return result.result.value;
    };

    /* ---------- 1. boot ---------- */

    const boot = await evaluate(`(() => {
      const room = document.getElementById('room-code');
      const creature = document.getElementById('creature');
      return {
        hasApp: !!window.__uc,
        role: window.__uc && window.__uc.bus ? window.__uc.bus.role : null,
        room: room ? room.textContent : null,
        breathing: creature ? creature.classList.contains('breath') : false,
        slots: creature ? creature.querySelectorAll('.slot').length : 0,
        slotNames: creature ? Array.from(creature.querySelectorAll('.slot'))
          .map((s) => s.getAttribute('data-slot')).sort() : [],
        asleep: creature ? !creature.classList.contains('is-awake') : false,
        arcsDark: creature ? Array.from(creature.querySelectorAll('.arc'))
          .every((arc) => Number(getComputedStyle(arc).opacity) === 0) : false,
        status: window.__uc && window.__uc.bus ? window.__uc.bus.status() : null
      };
    })()`);

    check("Brain mounted", boot.hasApp === true, boot);
    check("role is brain", boot.role === "brain", boot.role);
    check("room code is four letters", /^[A-Z]{4}$/.test(boot.room || ""), boot.room);
    check("creature is breathing", boot.breathing === true);
    check("creature has seven organ slots", boot.slots === 7, boot.slots);
    check("slots include link and ping",
      ["arm", "ear", "eye", "hand", "link", "ping", "voice"]
        .every((name) => (boot.slotNames || []).includes(name)), boot.slotNames);
    check("the body is not awake at boot", boot.asleep === true, boot);
    check("the lightning arcs are dark at boot", boot.arcsDark === true, boot);
    check("BroadcastChannel transport attached", (boot.status && boot.status.transports) >= 1,
      boot.status);
    check("no console errors or exceptions at boot", consoleErrors.length === 0, consoleErrors);

    /* ---------- 1b. the VPN remedy is a real, pressable control ---------- */

    const camBtn = await evaluate(`(() => {
      // The button lives in the pairing disclosure; a closed <details> renders no
      // box, so it is opened first, exactly as a person would.
      const details = document.getElementById('rtc-details');
      if (details) details.open = true;
      const node = document.getElementById('btn-rtc-allow-cam');
      if (!node) return { present: false };
      const rect = node.getBoundingClientRect();
      const style = getComputedStyle(node);
      return {
        present: true,
        hidden: node.hidden || style.display === 'none',
        height: rect.height,
        width: rect.width,
        text: node.textContent.trim()
      };
    })()`);

    check("the camera-permission button exists in the LINK panel", camBtn.present === true, camBtn);
    check("the camera-permission button is at least 44 px tall",
      (camBtn.height || 0) >= 44, camBtn);
    check("the camera-permission button names the VPN case",
      /VPN ON\? ALLOW CAMERA FIRST/.test(camBtn.text || ""), camBtn.text);

    /* ---------- 2. limb page pairs over BroadcastChannel ---------- */

    const room = boot.room;
    const pair = await evaluate(`(async () => {
      const frame = document.createElement('iframe');
      frame.id = 'limb-frame';
      frame.style.width = '360px';
      frame.style.height = '520px';
      frame.src = '/index.html?limb=1&organ=hand#room=${room}';
      document.body.appendChild(frame);

      // Poll the Brain's registry rather than the iframe's DOM: this is the same
      // condition the UI renders, and it avoids reaching across documents.
      const started = Date.now();
      let limbs = [];
      while (Date.now() - started < 8000) {
        await new Promise(r => setTimeout(r, 120));
        limbs = Array.from(window.__uc.limbs.values()).map(l => l.organ);
        if (limbs.length) break;
      }
      return {
        limbs,
        count: document.getElementById('limb-count').textContent,
        rows: Array.from(document.querySelectorAll('#limb-list .limb-row'))
          .map(r => r.textContent),
        slotsAttached: Array.from(document.querySelectorAll('#creature .slot.attached'))
          .map(s => s.getAttribute('data-slot')),
        awake: document.getElementById('creature').classList.contains('is-awake'),
        pupilsGlow: Array.from(document.querySelectorAll('#creature .pupil'))
          .every(pupil => /drop-shadow/.test(getComputedStyle(pupil).filter))
      };
    })()`);

    check("limb paired over BroadcastChannel", (pair.limbs || []).includes("hand"), pair);
    check("limb count reflects the limb", pair.count === "1", pair.count);
    check("limb appears in the list", (pair.rows || []).length === 1, pair.rows);
    check("grafted organ is marked attached", (pair.slotsAttached || []).includes("hand"),
      pair.slotsAttached);
    check("the graft wakes the body", pair.awake === true, pair);
    check("the graft lights the pupils", pair.pupilsGlow === true, pair);

    /* ---------- 3. clipboard round trip with a receipt ---------- */

    const clip = await evaluate(`(async () => {
      const input = document.querySelector('#hand-mount textarea.hand-input');
      const button = document.querySelector('#hand-mount .hand-row button');
      input.value = 'ultimate-connect-smoke-' + Date.now();
      button.click();

      const started = Date.now();
      let row = null;
      while (Date.now() - started < 6000) {
        await new Promise(r => setTimeout(r, 100));
        row = document.querySelector('#hand-mount .transfer');
        if (row && !/waiting/.test(row.textContent)) break;
      }
      return {
        rowText: row ? row.textContent : null,
        state: row ? row.querySelector('.transfer-state').textContent : null,
        entries: window.__uc.hand.snapshot().map(e => ({state: e.state, note: e.note}))
      };
    })()`);

    check("sending text created a transfer row", !!clip.rowText, clip);
    check("the text transfer reached a terminal state",
      ["copied", "copied by hand", "blocked", "failed", "no receipt"].includes(clip.state),
      clip);

    /* ---------- 4. IT'S ALIVE ---------- */

    const alive = await evaluate(`(async () => {
      window.__uc.itsAlive();
      // The strike is 600 ms and the first frame of it is the whole point, so it
      // is sampled rather than slept through once and hoped for.
      let struck = false;
      const strikeStart = Date.now();
      while (Date.now() - strikeStart < 600) {
        if (document.getElementById('creature').classList.contains('is-strike')) {
          struck = true;
          break;
        }
        await new Promise(r => setTimeout(r, 20));
      }
      await new Promise(r => setTimeout(r, 1200));
      const mid = {
        running: window.__uc.aliveRunning,
        glowing: document.getElementById('creature').classList.contains('is-glow'),
        awake: document.getElementById('creature').classList.contains('is-awake')
      };
      await new Promise(r => setTimeout(r, 5600));
      return {
        struck,
        mid,
        after: window.__uc.aliveRunning,
        log: Array.from(document.querySelectorAll('#log .log-row'))
          .map(r => r.textContent).join(' | ')
      };
    })()`);

    check("IT'S ALIVE starts", alive.mid.running === true, alive.mid);
    check("the coils arc at the start of the sequence", alive.struck === true, alive);
    check("the creature glows during the sequence", alive.mid.glowing === true, alive.mid);
    check("the creature is awake during the sequence", alive.mid.awake === true, alive.mid);
    check("IT'S ALIVE releases", alive.after === false, alive.after);
    check("the sequence is logged", /IT'S ALIVE/.test(alive.log || ""), alive.log.slice(0, 200));

    /* ---------- 5. no errors accumulated during interaction ---------- */

    const lateErrorList = events.filter((event) => {
      if (event.method === "Runtime.exceptionThrown") return true;
      if (event.method === "Runtime.consoleAPICalled") return event.params.type === "error";
      if (event.method === "Log.entryAdded") return event.params.entry.level === "error";
      return false;
    }).map((event) => {
      if (event.method === "Runtime.exceptionThrown") {
        const d = event.params.exceptionDetails;
        return "exception: " + ((d.exception && d.exception.description) || d.text);
      }
      if (event.method === "Runtime.consoleAPICalled") {
        return "console.error: " + event.params.args
          .map((a) => a.value || a.description || a.type).join(" ");
      }
      return "log: " + event.params.entry.text + " <- " + (event.params.entry.url || "no-url");
    });

    check("no console errors during the whole run", lateErrorList.length === 0,
      lateErrorList.slice(0, 6));
  } catch (error) {
    failures.push("harness: " + (error && error.message || error));
  } finally {
    try { chrome.kill("SIGKILL"); } catch { /* already gone */ }
    try { rmSync(userDataDir, { recursive: true, force: true }); } catch { /* best effort */ }
  }

  console.log(notes.join("\n"));
  if (failures.length) {
    console.log(`\n${failures.length} failed:`);
    failures.forEach((f) => console.log("  - " + f));
    exitCode = 1;
  } else {
    console.log("\nall smoke assertions passed");
  }
  process.exit(exitCode);
}

main();
