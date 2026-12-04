#!/usr/bin/env node
/**
 * Dev checks for ULTIMATE CONNECT.
 *
 * Three modes:
 *
 *   node tools/dev-check.mjs              syntax-check every js file + run unit tests
 *   node tools/dev-check.mjs --file X.js  syntax-check one file (used by the save hook)
 *   node tools/dev-check.mjs --log "..."  append a dated DEVLOG entry (session hook)
 *
 * Exit codes are meaningful because Kiro hooks read them:
 *   0  everything passed
 *   1  a check failed; stderr carries the reason
 *
 * No dependencies. Runs on the Node that ships with the machine.
 */
import { execFileSync } from "node:child_process";
import { existsSync, readdirSync, readFileSync, writeFileSync, appendFileSync } from "node:fs";
import { dirname, join, relative } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, "..");
const DEVLOG = join(ROOT, "DEVLOG.md");

function walk(dir, out = []) {
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    if (entry.name === "node_modules" || entry.name.startsWith(".")) continue;
    const full = join(dir, entry.name);
    // js/vendor/ holds third-party code checked in byte-identical to upstream, so
    // a future diff against the release still means something. Linting it here
    // would only produce failures we are not allowed to fix. Its header and its
    // LICENSE-qrcode.txt carry the provenance instead.
    if (entry.isDirectory() && relative(ROOT, full) === "js/vendor") continue;
    if (entry.isDirectory()) walk(full, out);
    else if (entry.name.endsWith(".js") || entry.name.endsWith(".mjs")) out.push(full);
  }
  return out;
}

function syntaxCheck(files) {
  const failures = [];
  for (const file of files) {
    try {
      execFileSync(process.execPath, ["--check", file], { stdio: "pipe" });
    } catch (error) {
      const message = String(error.stderr || error.message || "").trim();
      failures.push({ file, message });
    }
  }
  return failures;
}

function unitTests() {
  const testDir = join(ROOT, "tests");
  if (!existsSync(testDir)) return { ok: true, skipped: true };

  const unitTests = readdirSync(testDir).filter((name) => /\.test\.mjs$/.test(name));
  if (!unitTests.length) return { ok: true, skipped: true };

  try {
    const output = execFileSync(
      process.execPath,
      ["--test", ...unitTests.map((name) => join("tests", name))],
      { cwd: ROOT, stdio: "pipe", encoding: "utf8" }
    );
    return { ok: true, output };
  } catch (error) {
    return {
      ok: false,
      output: String(error.stdout || "") + String(error.stderr || "")
    };
  }
}

/* ---------- mode: append a DEVLOG entry ---------- */

function appendLog(text) {
  const stamp = new Date().toISOString().slice(0, 10);
  const line = `- ${stamp} — ${text.trim()}\n`;

  if (!existsSync(DEVLOG)) {
    writeFileSync(DEVLOG, "# DEVLOG\n\nDated entries, newest last.\n\n" + line, "utf8");
    return;
  }

  const current = readFileSync(DEVLOG, "utf8");
  const heading = `## ${stamp}`;

  if (current.includes(heading)) {
    // Keep one section per day: add to the day that already exists.
    appendFileSync(DEVLOG, `- ${text.trim()}\n`, "utf8");
    return;
  }
  appendFileSync(DEVLOG, `\n${heading}\n\n${line}`, "utf8");
}

/* ---------- modes ---------- */

const args = process.argv.slice(2);
const fileFlag = args.indexOf("--file");
const logFlag = args.indexOf("--log");

if (fileFlag !== -1) {
  const target = args[fileFlag + 1];
  if (!target || !existsSync(target)) {
    console.error(`dev-check: no such file: ${target || "(none given)"}`);
    process.exit(1);
  }
  const failures = syntaxCheck([target]);
  if (failures.length) {
    for (const failure of failures) {
      console.error(`dev-check: syntax error in ${relative(ROOT, failure.file)}`);
      console.error(failure.message);
    }
    process.exit(1);
  }
  console.log(`dev-check: ${relative(ROOT, target)} ok`);
  process.exit(0);
}

if (logFlag !== -1) {
  const text = args[logFlag + 1];
  if (!text) {
    console.error("dev-check: --log needs text");
    process.exit(1);
  }
  appendLog(text);
  console.log("dev-check: DEVLOG updated");
  process.exit(0);
}

/* ---------- default: full check ---------- */

const appFiles = [
  join(ROOT, "app.js"),
  ...walk(join(ROOT, "js"))
].filter((file) => existsSync(file));

const toolFiles = walk(join(ROOT, "tools"));
const failures = syntaxCheck([...appFiles, ...toolFiles]);

if (failures.length) {
  for (const failure of failures) {
    console.error(`syntax error: ${relative(ROOT, failure.file)}`);
    console.error(failure.message);
  }
  process.exit(1);
}

console.log(`syntax: ${appFiles.length + toolFiles.length} files ok`);

const tests = unitTests();
if (tests.skipped) {
  console.log("tests: none found");
} else if (!tests.ok) {
  console.error("tests failed:");
  console.error(tests.output);
  process.exit(1);
} else {
  const summary = (tests.output.match(/# (pass|fail) \d+/g) || []).join(", ");
  console.log(`tests: ok${summary ? " (" + summary + ")" : ""}`);
}

console.log("dev-check: all green");
