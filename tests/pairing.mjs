/**
 * ULTIMATE CONNECT — cross-device pairing test.
 *
 * Two *separate* Chrome profiles. Separate profiles have separate BroadcastChannel
 * scopes and separate storage, so BroadcastChannel cannot carry a single message
 * between them. If this test passes, the only path the protocol could have taken is
 * the WebRTC data channel built from two hand-carried codes — which is exactly what
 * a phone and a computer on a LAN do.
 *
 * The handshake is driven through the real UI on both sides:
 *   1. Brain: click CREATE OFFER CODE, read the textarea
 *   2. Limb:  paste the offer, click ACCEPT OFFER, read the answer textarea
 *   3. Brain: paste the answer, click ACCEPT ANSWER
 *   4. Assert the phone appears as a live limb, then send text over that link
 *
 * Requires: Chrome, and the app served on http://127.0.0.1:8811.
 *   python3 -m http.server 8811
 *   node tests/pairing.mjs
 */
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const URL_BASE = process.env.UC_URL || "http://127.0.0.1:8811/index.html";
const CHROME = process.env.UC_CHROME ||
  "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const BASE_PORT = Number(process.env.UC_CDP_PORT || 9340);
/** An iPhone 14 viewport: the size the brief asks the limb to survive. */
const PHONE = { width: 390, height: 844, deviceScaleFactor: 2, mobile: true };

const failures = [];
const notes = [];

function check(label, condition, detail) {
  const text = condition
    ? `  ok   ${label}`
    : `  FAIL ${label}` + (detail === undefined ? "" : " -> " + JSON.stringify(detail).slice(0, 400));
  notes.push(text);
  if (!condition) failures.push(text.trim());
  return condition;
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function waitForHttp(url, timeoutMs = 25000) {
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

async function connect(wsUrl) {
  const socket = new WebSocket(wsUrl);
  await new Promise((resolve, reject) => {
    socket.addEventListener("open", resolve, { once: true });
    socket.addEventListener("error", reject, { once: true });
  });

  let nextId = 0;
  const pending = new Map();
  const errors = [];

  socket.addEventListener("message", (event) => {
    const message = JSON.parse(event.data);
    if (message.id && pending.has(message.id)) {
      const waiter = pending.get(message.id);
      pending.delete(message.id);
      if (message.error) waiter.reject(new Error(JSON.stringify(message.error)));
      else waiter.resolve(message.result);
      return;
    }
    if (message.method === "Runtime.exceptionThrown") {
      const d = message.params.exceptionDetails;
      errors.push("exception: " + ((d.exception && d.exception.description) || d.text));
    } else if (message.method === "Runtime.consoleAPICalled" && message.params.type === "error") {
      errors.push("console.error: " + message.params.args
        .map((a) => a.value || a.description || a.type).join(" "));
    } else if (message.method === "Log.entryAdded" && message.params.entry.level === "error") {
      const entry = message.params.entry;
      errors.push("log: " + entry.text + " <- " + (entry.url || "no-url"));
    }
  });

  function send(method, params) {
    return new Promise((resolve, reject) => {
      const id = ++nextId;
      pending.set(id, { resolve, reject });
      socket.send(JSON.stringify({ id, method, params: params || {} }));
    });
  }

  async function evaluate(expression, timeoutMs = 40000) {
    const result = await Promise.race([
      send("Runtime.evaluate", { expression, awaitPromise: true, returnByValue: true }),
      new Promise((_, reject) =>
        setTimeout(() => reject(new Error("evaluate timed out")), timeoutMs))
    ]);
    if (result.exceptionDetails) {
      const d = result.exceptionDetails;
      throw new Error((d.exception && d.exception.description) || d.text);
    }
    return result.result.value;
  }

  return { send, evaluate, errors, socket };
}

/** Each side is its own Chrome profile, so BroadcastChannel is genuinely isolated. */
async function launchIsolated(name, port) {
  const profile = mkdtempSync(join(tmpdir(), `uc-${name}-`));
  const child = spawn(CHROME, [
    "--headless=new",
    "--disable-gpu",
    "--no-first-run",
    "--no-default-browser-check",
    "--disable-extensions",
    "--disable-background-networking",
    "--disable-sync",
    "--mute-audio",
    // Headless Chrome hides host ICE candidates behind mDNS .local names, which
    // this environment cannot resolve. Real devices on a LAN resolve them through
    // the OS; the headless harness needs real host addresses to exercise WebRTC.
    "--disable-features=WebRtcHideLocalIpsWithMdns",
    "--autoplay-policy=no-user-gesture-required",
    `--user-data-dir=${profile}`,
    `--remote-debugging-port=${port}`,
    "about:blank"
  ], { stdio: ["ignore", "pipe", "pipe"] });
  child.stderr.setEncoding("utf8");
  child.stderr.on("data", () => {});

  const up = await waitForHttp(`http://127.0.0.1:${port}/json/version`);
  if (!up) throw new Error(name + ": Chrome did not expose a debugging port");
  return { child, profile, port };
}

async function openIn(instance, url, viewport) {
  const res = await fetch(`http://127.0.0.1:${instance.port}/json/new?${encodeURIComponent(url)}`,
    { method: "PUT" });
  const target = await res.json();
  const page = await connect(target.webSocketDebuggerUrl);
  await page.send("Runtime.enable");
  await page.send("Log.enable");
  await page.send("Page.enable");
  // Chrome gathers ICE candidates on every interface only for a page that holds
  // camera or microphone permission. Without it, it offers just the default-route
  // address, and on a machine whose default route is a VPN tunnel the two profiles
  // never meet. A phone that has granted the camera for EYE behaves the same way.
  await page.send("Browser.grantPermissions", {
    origin: new URL(url).origin, permissions: ["audioCapture", "videoCapture"]
  });
  if (viewport) {
    await page.send("Emulation.setDeviceMetricsOverride", {
      width: viewport.width,
      height: viewport.height,
      deviceScaleFactor: viewport.deviceScaleFactor,
      mobile: viewport.mobile
    });
  }
  await page.send("Page.navigate", { url });
  await sleep(1600);
  return page;
}

async function main() {
  if (!(await waitForHttp(URL_BASE))) {
    console.error(`The app is not being served at ${URL_BASE}.`);
    console.error("Start it first:  python3 -m http.server 8811");
    process.exit(2);
  }

  const instances = [];
  let exitCode = 0;

  try {
    const computer = await launchIsolated("computer", BASE_PORT);
    instances.push(computer);
    const phone = await launchIsolated("phone", BASE_PORT + 1);
    instances.push(phone);

    /* ---------- 1. the brain, on the computer ---------- */

    const brainPage = await openIn(computer, URL_BASE,
      { width: 1440, height: 900, deviceScaleFactor: 1, mobile: false });

    const boot = await brainPage.evaluate(`(() => {
      const el = document.getElementById('room-code');
      return { room: el ? el.textContent.trim() : null, hasApp: !!window.__uc,
               role: window.__uc && window.__uc.bus ? window.__uc.bus.role : null };
    })()`);
    check("Brain booted on the computer", boot.hasApp && /^[A-Z]{4}$/.test(boot.room || ""), boot);

    /* ---------- 2. the phone, a separate profile ---------- */

    const phoneUrl = `${URL_BASE}?limb=1&organ=hand#room=${boot.room}`;
    const phonePage = await openIn(phone, phoneUrl, PHONE);

    const phoneBoot = await phonePage.evaluate(`(() => {
      const pair = document.querySelector('.pair');
      const inputs = pair ? pair.querySelectorAll('textarea') : [];
      const buttons = pair ? Array.from(pair.querySelectorAll('button')) : [];
      const byText = (re) => buttons.some(b => re.test(b.textContent));
      return {
        hasApp: !!window.__uc,
        role: window.__uc && window.__uc.bus ? window.__uc.bus.role : null,
        organ: window.__uc ? window.__uc.organ : null,
        hasPairSection: !!pair,
        textareas: inputs.length,
        hasAccept: byText(/ACCEPT OFFER/),
        hasCopy: byText(/COPY ANSWER/),
        // A control pushed off-screen on a 390px phone is unusable however it looks.
        overflows: document.documentElement.scrollWidth > window.innerWidth + 1,
        width: window.innerWidth
      };
    })()`);

    check("limb booted on the phone", phoneBoot.hasApp === true, phoneBoot);
    check("limb page renders as a limb, not the brain shell",
      phoneBoot.role === "limb", phoneBoot.role);
    check("phone shows PAIR WITH THE COMPUTER", phoneBoot.hasPairSection === true, phoneBoot);
    check("phone has both code boxes", phoneBoot.textareas === 2, phoneBoot.textareas);
    check("phone has ACCEPT OFFER", phoneBoot.hasAccept === true, phoneBoot);
    check("phone has COPY ANSWER", phoneBoot.hasCopy === true, phoneBoot);
    check("layout does not overflow a 390px phone",
      phoneBoot.overflows === false, phoneBoot.overflows);

    /* ---------- 3. prove the two contexts are isolated ---------- */

    const isolation = await phonePage.evaluate(`(async () => {
      // A probe channel inside the phone's own profile. It SHOULD hear the phone's
      // own limb chatter, because that is the same profile. What it must never hear
      // is the Brain, which lives in the other profile and has its own channel.
      const selfId = window.__uc && window.__uc.bus ? window.__uc.bus.selfId : null;
      const channel = new BroadcastChannel('ultimate-connect:${boot.room}');
      const heard = await new Promise((resolve) => {
        const timer = setTimeout(() => resolve([]), 1200);
        const seen = [];
        channel.onmessage = (event) => seen.push(event.data);
        channel.postMessage({ type: 'probe-from-phone', at: Date.now() });
        setTimeout(() => { clearTimeout(timer); resolve(seen); }, 1200);
      });
      channel.close();
      return {
        selfId,
        total: heard.length,
        fromBrain: heard.filter(m => m && String(m.from || '').indexOf('brain') === 0).length,
        senders: heard.map(m => m && m.from)
      };
    })()`);

    // The meaningful assertion: not one message from the Brain reached this profile.
    // If any had, the pairing below could have been carried by BroadcastChannel and
    // would prove nothing about WebRTC.
    check("no message from the Brain crosses into the phone's profile",
      isolation.fromBrain === 0, isolation);
    check("the phone only hears its own profile's channel",
      Array.isArray(isolation.senders) &&
        isolation.senders.every((from) => typeof from === "string" && from.indexOf("limb") === 0),
      isolation);

    /* ---------- 4. offer from the computer ---------- */

    const offer = await brainPage.evaluate(`(async () => {
      document.getElementById('btn-rtc-offer').click();
      const started = Date.now();
      while (Date.now() - started < 15000) {
        await new Promise(r => setTimeout(r, 150));
        const value = document.getElementById('rtc-offer-out').value;
        if (value && value.length > 40) {
          return { code: value, status: document.getElementById('rtc-status').textContent };
        }
      }
      return { code: null, status: document.getElementById('rtc-status').textContent };
    })()`, 25000);

    check("computer produced an offer code", !!offer.code,
      { status: offer.status, length: offer.code ? offer.code.length : 0 });
    if (!offer.code) throw new Error("no offer code: " + offer.status);

    /* ---------- 5. the phone answers ---------- */

    const answer = await phonePage.evaluate(`(async () => {
      const boxes = document.querySelectorAll('.pair textarea');
      boxes[0].value = ${JSON.stringify(offer.code)};
      boxes[0].dispatchEvent(new Event('input', { bubbles: true }));

      const acceptBtn = Array.from(document.querySelectorAll('.pair button'))
        .find(b => /ACCEPT OFFER/.test(b.textContent));
      acceptBtn.click();

      const started = Date.now();
      let code = '';
      while (Date.now() - started < 20000) {
        await new Promise(r => setTimeout(r, 200));
        code = boxes[1].value;
        if (code && code.length > 40) break;
      }
      const copyBtn = Array.from(document.querySelectorAll('.pair button'))
        .find(b => /COPY ANSWER/.test(b.textContent));
      return {
        code,
        status: document.querySelector('.pair .rtc-status').textContent,
        copyEnabled: copyBtn ? !copyBtn.disabled : false
      };
    })()`, 30000);

    check("phone produced an answer code", !!answer.code,
      { status: answer.status, length: answer.code ? answer.code.length : 0 });
    check("COPY ANSWER is enabled once the code exists", answer.copyEnabled === true, answer);
    if (!answer.code) throw new Error("no answer code: " + answer.status);

    /* ---------- 6. empty answer validation ---------- */

    const emptyValidation = await brainPage.evaluate(`(async () => {
      const details = document.getElementById('rtc-details');
      const input = document.getElementById('rtc-answer-in');
      const btn = document.getElementById('btn-rtc-accept');
      const status = document.getElementById('rtc-status');
      const startStatus = status.textContent;

      // Open the disclosure so the input is visible (a real user must open it first)
      if (!details.open) details.open = true;

      // Clear any previous value and try to click with empty input
      input.value = '';
      input.dispatchEvent(new Event('input', { bubbles: true }));

      btn.click();

      await new Promise(r => setTimeout(r, 100));

      return {
        startStatus,
        afterStatus: status.textContent,
        statusRole: status.getAttribute('role'),
        statusLive: status.getAttribute('aria-live'),
        inputInvalid: input.getAttribute('aria-invalid'),
        focusedId: document.activeElement ? document.activeElement.id : null
      };
    })()`);

    check("empty answer click sets focus on rtc-answer-in",
      emptyValidation.focusedId === "rtc-answer-in", emptyValidation);
    check("empty answer sets aria-invalid=true on input",
      emptyValidation.inputInvalid === "true", emptyValidation);
    check("status is accessible live region",
      emptyValidation.statusRole === "status" && emptyValidation.statusLive === "assertive",
      { role: emptyValidation.statusRole, live: emptyValidation.statusLive });
    check("empty answer produces error status",
      /paste.*answer/i.test(emptyValidation.afterStatus), emptyValidation.afterStatus);

    const invalidClears = await brainPage.evaluate(`(async () => {
      const input = document.getElementById('rtc-answer-in');
      const before = input.getAttribute('aria-invalid');

      input.value = 'some-text';
      input.dispatchEvent(new Event('input', { bubbles: true }));

      await new Promise(r => setTimeout(r, 50));

      return {
        before,
        after: input.getAttribute('aria-invalid')
      };
    })()`);

    check("typing clears aria-invalid",
      invalidClears.before === "true" && invalidClears.after === null,
      invalidClears);

    /* ---------- 7. the computer accepts; the channel opens ---------- */

    const paired = await brainPage.evaluate(`(async () => {
      const input = document.getElementById('rtc-answer-in');
      input.value = ${JSON.stringify(answer.code)};
      input.dispatchEvent(new Event('input', { bubbles: true }));
      document.getElementById('btn-rtc-accept').click();

      const started = Date.now();
      let limbs = [];
      let transports = [];
      while (Date.now() - started < 30000) {
        await new Promise(r => setTimeout(r, 200));
        limbs = Array.from(window.__uc.limbs.values())
          .map(l => ({ organ: l.organ, transport: l.transport }));
        transports = window.__uc.bus.names();
        if (limbs.length) break;
      }
      return {
        limbs,
        transports,
        status: document.getElementById('rtc-status').textContent,
        limbCount: document.getElementById('limb-count').textContent,
        rows: Array.from(document.querySelectorAll('#limb-list .limb-row')).map(r => r.textContent)
      };
    })()`, 40000);

    check("phone appeared as a live limb over WebRTC",
      (paired.limbs || []).some((l) => l.transport === "rtc"), paired);
    check("the attached limb is the hand", (paired.limbs || []).some((l) => l.organ === "hand"),
      paired.limbs);
    check("the brain bus carries the rtc transport",
      (paired.transports || []).includes("rtc"), paired.transports);
    check("limb count is 1", paired.limbCount === "1", paired.limbCount);
    check("limb list shows the paired phone", (paired.rows || []).length === 1, paired.rows);

    /* ---------- 8. the protocol works over the paired channel ---------- */

    const clip = await brainPage.evaluate(`(async () => {
      const input = document.querySelector('#hand-mount textarea.hand-input');
      const button = document.querySelector('#hand-mount .hand-row button');
      input.value = 'pairing-' + Date.now();
      button.click();

      const started = Date.now();
      let row = null;
      while (Date.now() - started < 10000) {
        await new Promise(r => setTimeout(r, 150));
        row = document.querySelector('#hand-mount .transfer');
        if (row && !/waiting/.test(row.textContent)) break;
      }
      return {
        rowText: row ? row.textContent : null,
        entries: window.__uc.hand.snapshot().map(e => ({ state: e.state, note: e.note }))
      };
    })()`, 25000);

    check("clipboard text crossed the WebRTC link", !!clip.rowText, clip);
    check("a receipt came back over WebRTC",
      (clip.entries || []).some((e) => ["copied", "manual", "blocked"].includes(e.state)),
      clip.entries);

    const received = await phonePage.evaluate(`(() => {
      const buffer = document.querySelector('.hand-buffer');
      return {
        buffer: buffer ? buffer.textContent.trim() : null,
        rows: Array.from(document.querySelectorAll('.transfer')).map(r => r.textContent)
      };
    })()`);

    check("the phone recorded the received text",
      !!received.buffer && received.buffer.length > 0 && !/Nothing received/.test(received.buffer),
      received);

    /* ---------- 9. console hygiene on both sides ---------- */

    const brainErrors = brainPage.errors.filter((e) => !/favicon/i.test(e));
    const phoneErrors = phonePage.errors.filter((e) => !/favicon/i.test(e));

    check("no console errors on the computer", brainErrors.length === 0, brainErrors.slice(0, 5));
    check("no console errors on the phone", phoneErrors.length === 0, phoneErrors.slice(0, 5));
  } catch (error) {
    failures.push("harness: " + ((error && error.message) || error));
  } finally {
    for (const instance of instances) {
      try { instance.child.kill("SIGKILL"); } catch { /* already gone */ }
      try { rmSync(instance.profile, { recursive: true, force: true }); } catch { /* best effort */ }
    }
  }

  console.log(notes.join("\n"));
  if (failures.length) {
    console.log(`\n${failures.length} failed`);
    exitCode = 1;
  } else {
    console.log("\nall pairing assertions passed");
  }
  process.exit(exitCode);
}

main();
