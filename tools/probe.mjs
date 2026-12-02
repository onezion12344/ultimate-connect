#!/usr/bin/env node
/**
 * Loads a page in headless Chrome and prints every console message and exception.
 *
 * This exists because a runtime error in a classic-script app is invisible from the
 * outside: the page still renders, so a DOM dump looks fine while the app never
 * mounted. This prints the actual throw site.
 *
 * Usage: node tools/probe.mjs [url]
 */
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const URL_TO_LOAD = process.argv[2] || "http://127.0.0.1:8811/index.html";
const CHROME = process.env.UC_CHROME ||
  "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const PORT = 9412;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const profile = mkdtempSync(join(tmpdir(), "uc-probe-"));
const child = spawn(CHROME, [
  "--headless=new", "--disable-gpu", "--no-first-run", "--mute-audio",
  `--user-data-dir=${profile}`, `--remote-debugging-port=${PORT}`, "about:blank"
], { stdio: ["ignore", "pipe", "pipe"] });
child.stderr.on("data", () => {});

for (let i = 0; i < 120; i++) {
  try { const r = await fetch(`http://127.0.0.1:${PORT}/json/version`); if (r.ok) break; } catch {}
  await sleep(120);
}

const res = await fetch(`http://127.0.0.1:${PORT}/json/new?` +
  encodeURIComponent("about:blank"), { method: "PUT" });
const target = await res.json();
const ws = new WebSocket(target.webSocketDebuggerUrl);
await new Promise((r) => ws.addEventListener("open", r, { once: true }));

let id = 0;
const pending = new Map();
const lines = [];

ws.addEventListener("message", (event) => {
  const m = JSON.parse(event.data);
  if (m.id && pending.has(m.id)) { pending.get(m.id)(m.result); pending.delete(m.id); return; }

  if (m.method === "Runtime.exceptionThrown") {
    const d = m.params.exceptionDetails;
    const desc = (d.exception && d.exception.description) || d.text;
    lines.push("EXCEPTION: " + desc);
    if (d.url) lines.push("  at " + d.url + ":" + d.lineNumber);
  } else if (m.method === "Runtime.consoleAPICalled") {
    const text = m.params.args.map((a) => a.value ?? a.description ?? a.type).join(" ");
    lines.push("console." + m.params.type + ": " + text);
    const frame = m.params.stackTrace && m.params.stackTrace.callFrames
      && m.params.stackTrace.callFrames[0];
    if (frame) lines.push("  at " + frame.url + ":" + frame.lineNumber);
  } else if (m.method === "Log.entryAdded") {
    const e = m.params.entry;
    lines.push("log." + e.level + ": " + e.text + (e.url ? " <- " + e.url : ""));
  }
});

const send = (method, params) => new Promise((r) => {
  const i = ++id;
  pending.set(i, r);
  ws.send(JSON.stringify({ id: i, method, params: params || {} }));
});

await send("Runtime.enable");
await send("Log.enable");
await send("Page.enable");
await send("Page.navigate", { url: URL_TO_LOAD });
await sleep(3000);

const state = await send("Runtime.evaluate", {
  expression: `JSON.stringify({
    ucDefined: typeof UC !== 'undefined',
    modules: typeof UC === 'object' ? Object.keys(UC).sort() : null,
    brainApp: typeof (typeof UC === 'object' && UC.BrainApp),
    hasApp: !!window.__uc,
    room: (document.getElementById('room-code') || {}).textContent
  })`,
  returnByValue: true
});

console.log("=== STATE ===");
console.log(state.result ? state.result.value : "(no state)");
console.log("\n=== CONSOLE (" + lines.length + ") ===");
console.log(lines.length ? lines.join("\n") : "(clean)");

try { child.kill("SIGKILL"); } catch {}
try { rmSync(profile, { recursive: true, force: true }); } catch {}
process.exit(0);
