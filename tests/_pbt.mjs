/**
 * Seeded property-based testing, with no dependency.
 *
 * The repository ships without a package manager entry, a lockfile or a dev
 * dependency, so random testing is built here instead of installed: a mulberry32
 * PRNG, a handful of generators, and `forAll`.
 *
 * Why seeded: a property that fails once in a hundred CI runs teaches nothing.
 * Every run takes its numbers from a fixed seed, so a failure is reproducible
 * from the error message alone — `{ seed, runs: index + 1 }` replays it.
 *
 * Properties are synchronous. `forAll` cannot await, which keeps failure
 * reporting simple and covers what this repo tests: pure functions.
 */
import { inspect } from "node:util";

const DEFAULT_RUNS = 200;
const DEFAULT_SEED = 0x5eed;
const SHOW_LIMIT = 600;

/* ================= the numbers ================= */

/**
 * mulberry32 — small, fast, and good enough to shuffle test inputs.
 * `seed` is a 32-bit integer; the returned function yields floats in [0, 1).
 */
export function mulberry32(seed) {
  let state = seed >>> 0;
  return function next() {
    state = (state + 0x6d2b79f5) >>> 0;
    let t = state;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/**
 * One stream per run, derived from the suite seed and the run index.
 *
 * Per-run streams rather than one long stream: a failure at run 137 can then be
 * replayed by asking for 138 runs of the same seed, without depending on
 * anything the earlier runs consumed.
 */
function runSeed(seed, run) {
  let x = (seed >>> 0) ^ Math.imul(run + 1, 0x9e3779b1);
  x = Math.imul(x ^ (x >>> 16), 0x21f0aaad);
  x = Math.imul(x ^ (x >>> 15), 0x735a2d97);
  return (x ^ (x >>> 15)) >>> 0;
}

/* ================= generators =================
   A generator is a plain function (rng) -> value. Composition is just calling
   one from another, which keeps a generator readable at the call site. */

/** Integers in [min, max], both ends included. */
export function int(min, max) {
  if (!(max >= min)) throw new RangeError("int: max must be >= min");
  const span = max - min + 1;
  return (rng) => min + Math.floor(rng() * span);
}

/** One element of a non-empty list. */
export function pick(values) {
  if (!values || !values.length) throw new RangeError("pick: empty list");
  return (rng) => values[Math.floor(rng() * values.length)];
}

export function bool() {
  return (rng) => rng() < 0.5;
}

export function constant(value) {
  return () => value;
}

/** Transform a generated value. `fn` also receives the rng, for a second draw. */
export function mapOf(generator, fn) {
  return (rng) => fn(generator(rng), rng);
}

/** Choose one of several generators. Accepts an array or a rest argument. */
export function oneOf(generators, ...rest) {
  const list = Array.isArray(generators) ? generators : [generators, ...rest];
  if (!list.length) throw new RangeError("oneOf: no generators");
  return (rng) => list[Math.floor(rng() * list.length)](rng);
}

const ASCII_CHARS = (() => {
  const chars = [];
  for (let code = 0x20; code <= 0x7e; code++) chars.push(String.fromCharCode(code));
  // Control characters matter: a codec that only survives printable ASCII is not
  // a codec. NUL and newline are where JSON escaping and UTF-8 encoders differ.
  for (const code of [0x00, 0x01, 0x09, 0x0a, 0x0d, 0x1f, 0x7f]) {
    chars.push(String.fromCharCode(code));
  }
  return chars;
})();

/** A string of 0..maxLength ASCII characters, control characters included. */
export function asciiString(maxLength = 40) {
  return (rng) => {
    const length = Math.floor(rng() * (maxLength + 1));
    let out = "";
    for (let i = 0; i < length; i++) {
      out += ASCII_CHARS[Math.floor(rng() * ASCII_CHARS.length)];
    }
    return out;
  };
}

const UNICODE_PIECES = [
  "a", "Z", "0", " ", "-", "\"", "\\", "/", "\n", "\r\n", "\t", "\u0000", "\u007f",
  "é", "ü", "ß", "Ж", "ש", "ق", "あ", "ア", "한", "中", "文", "漢", "字",
  "e\u0301",                 // a combining mark: one grapheme, two code units
  "\u2028", "\uFEFF",        // line separator, byte-order mark
  "🙂", "🚀", "🧪", "👩\u200d🔬", // astral pairs, and a ZWJ sequence
  "\uD800", "\uDC00", "\uDBFF", "\uDFFF" // lone surrogates: legal in a JS string
];

/**
 * A string of 0..maxLength code points drawn from a pool that includes CJK,
 * emoji, combining marks, and lone surrogates.
 *
 * Lone surrogates are the interesting case: they exist in a JS string, they do
 * not exist in UTF-8, and any encoder that is not careful either drops them or
 * turns them into U+FFFD — which silently breaks a round trip.
 */
export function unicodeString(maxLength = 40) {
  return (rng) => {
    const length = Math.floor(rng() * (maxLength + 1));
    let out = "";
    for (let i = 0; i < length; i++) {
      out += UNICODE_PIECES[Math.floor(rng() * UNICODE_PIECES.length)];
    }
    return out;
  };
}

/** An array of 0..maxLength items, each from `generator`. */
export function arrayOf(generator, maxLength = 8) {
  return (rng) => {
    const length = Math.floor(rng() * (maxLength + 1));
    const out = [];
    for (let i = 0; i < length; i++) out.push(generator(rng));
    return out;
  };
}

/** An object with exactly the keys of `spec` ({key: generator}). */
export function objectOf(spec) {
  const keys = Object.keys(spec);
  return (rng) => {
    const out = {};
    for (const key of keys) out[key] = spec[key](rng);
    return out;
  };
}

/**
 * Arbitrary JSON-like values, up to `maxDepth` of nesting.
 *
 * The key pool is deliberately protocol-shaped — `v`, `room`, `from`, `type`,
 * `payload` — so the generator lands near-miss envelopes rather than only
 * producing shapes the validator rejects on line one.
 */
export function jsonValue(maxDepth = 3) {
  const leaves = [
    constant(null),
    constant(true),
    constant(false),
    constant(0),
    constant(-0),
    constant(""),
    int(-1000000, 1000000),
    (rng) => rng() * 2000 - 1000,
    asciiString(24),
    unicodeString(24)
  ];
  const keys = [
    "v", "room", "from", "to", "type", "ts", "payload", "id",
    "text", "url", "data", "level", "peak", "jpeg", "size", "chunk", "organ", "caps"
  ];

  function build(rng, depth) {
    const roll = rng();
    if (depth <= 0 || roll < 0.55) {
      return leaves[Math.floor(rng() * leaves.length)](rng);
    }
    if (roll < 0.8) {
      const length = Math.floor(rng() * 4);
      const out = [];
      for (let i = 0; i < length; i++) out.push(build(rng, depth - 1));
      return out;
    }
    const out = {};
    const count = Math.floor(rng() * 4);
    for (let i = 0; i < count; i++) {
      out[keys[Math.floor(rng() * keys.length)]] = build(rng, depth - 1);
    }
    return out;
  }

  return (rng) => build(rng, maxDepth);
}

/* ================= shrinking =================
   Top level only: strings try shorter prefixes, arrays try shorter prefixes.
   Anything else is reported as generated.

   Shrinking an object would mean deleting keys or truncating fields, and a
   truncated envelope fails for a different reason than the bug being reported —
   a shrink that changes the failure is worse than no shrink. The property's
   error message always prints the original input as well. */

function candidates(value) {
  if (typeof value === "string" && value.length > 0) {
    const out = ["", value.slice(0, value.length >> 1), value.slice(0, value.length - 1), value.slice(1)];
    return out.filter((candidate) => candidate.length < value.length);
  }
  if (Array.isArray(value) && value.length > 0) {
    const out = [[], value.slice(0, value.length >> 1), value.slice(0, value.length - 1), value.slice(1)];
    return out.filter((candidate) => candidate.length < value.length);
  }
  return [];
}

/**
 * Shrink by trying shorter prefixes until nothing smaller fails the same way.
 *
 * Comparison is on the failure *kind*, not the exact message: a message often
 * quotes the input ("too long: 21"), so an exact match would refuse to shrink.
 * `signature` collapses numbers to a placeholder, which lets "too long: 21"
 * shrink to "too long: 3" while keeping it distinct from a different failure.
 *
 * This matters because a shorter input usually fails for a *different* reason —
 * an empty string is rejected as "empty code" while the bug was in the length
 * bound — and reporting that shorter input would point the next reader at the
 * wrong line. Each step is strictly smaller, so this terminates.
 */
function signature(reason) {
  return String(reason).replace(/\d+/g, "#");
}

function shrink(property, value, reason) {
  const wanted = signature(reason);
  let best = value;
  let progress = true;
  while (progress) {
    progress = false;
    for (const candidate of candidates(best)) {
      const outcome = attempt(property, candidate);
      if (outcome && signature(outcome.reason) === wanted) {
        best = candidate;
        progress = true;
        break;
      }
    }
  }
  return best;
}

/* ================= running a property ================= */

/** Run the property once. Returns null on success, a report on failure. */
function attempt(property, value) {
  try {
    const result = property(value);
    if (result && typeof result.then === "function") {
      throw new Error("forAll cannot run an asynchronous property");
    }
    if (result === false) return { reason: "the property returned false" };
    return null;
  } catch (error) {
    return {
      reason: error && error.message ? error.message : String(error),
      error
    };
  }
}

/** JSON when it can, inspect when it cannot (a BigInt, a cycle, a function). */
function show(value) {
  let text;
  try {
    text = JSON.stringify(value);
  } catch (error) {
    text = undefined;
  }
  if (typeof text !== "string") {
    text = inspectValue(value);
  }
  if (text.length > SHOW_LIMIT) {
    text = text.slice(0, SHOW_LIMIT) + "… (" + (text.length - SHOW_LIMIT) + " more chars)";
  }
  return text;
}

function inspectValue(value) {
  // node:util is a test-only dependency on the Node that is already running.
  try {
    return inspect(value, { depth: 3, breakLength: 120, compact: true });
  } catch (error) {
    return String(value);
  }
}

function describeFailure(name, report) {
  const lines = [
    "property failed: " + name,
    "seed " + report.seed + ", run " + report.run + " of " + report.runs,
    "failing input: " + show(report.input),
    "reason: " + report.reason,
    "reproduce: the same seed with runs: " + (report.run + 1)
  ];
  if (show(report.shrunk) !== show(report.input)) {
    lines.splice(3, 0, "smallest failing input: " + show(report.shrunk));
  }
  return lines.join("\n");
}

/**
 * forAll(name, generator, property, {runs = 200, seed})
 *
 * Runs `property(value)` `runs` times. The property passes by returning anything
 * other than `false`, and fails by returning `false` or by throwing — so an
 * `assert` inside the property is the normal way to write one.
 *
 * Silence on success. On failure, throws an Error naming the seed, the run index
 * and the failing input, so the failure can be replayed from the message.
 */
export function forAll(name, generator, property, options = {}) {
  const runs = options.runs === undefined ? DEFAULT_RUNS : options.runs;
  const seed = options.seed === undefined ? DEFAULT_SEED : options.seed;

  for (let run = 0; run < runs; run++) {
    const rng = mulberry32(runSeed(seed, run));
    const input = generator(rng);
    const outcome = attempt(property, input);
    if (!outcome) continue;

    const shrunk = shrink(property, input, outcome.reason);
    const error = new Error(describeFailure(name, {
      seed: seed,
      run: run,
      runs: runs,
      input: input,
      shrunk: shrunk,
      reason: outcome.reason
    }));
    if (outcome.error) error.cause = outcome.error;
    throw error;
  }
}
