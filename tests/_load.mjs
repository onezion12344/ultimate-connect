/**
 * Loader for the browser's classic scripts inside `node --test`.
 *
 * The app ships as plain `<script>` files so it runs from file:// with no build
 * step. That makes ES imports impossible, so the tests evaluate the real file
 * source in a `vm` context with a small fake global. This is deliberate: the code
 * under test is byte-identical to the code the browser runs. A copied or
 * re-implemented module would let the tests pass while the app breaks.
 */
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import vm from "node:vm";

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, "..");

/** Minimal browser surface the pure modules touch. */
function makeGlobal() {
  const timers = [];
  const sandbox = {
    console,
    setTimeout: (fn, ms) => {
      const handle = setTimeout(fn, ms);
      timers.push(handle);
      return handle;
    },
    clearTimeout: (handle) => clearTimeout(handle),
    setInterval: (fn, ms) => setInterval(fn, ms),
    clearInterval: (handle) => clearInterval(handle),
    Date,
    Math,
    JSON,
    Promise,
    Map,
    Set,
    Array,
    Object,
    String,
    Number,
    Boolean,
    Error,
    RegExp,
    isFinite,
    parseInt,
    parseFloat,
    encodeURIComponent,
    decodeURIComponent,
    URL,
    TextEncoder,
    TextDecoder,
    Uint8Array,
    Blob: globalThis.Blob,
    crypto: globalThis.crypto,
    performance: globalThis.performance,
    navigator: { userAgent: "node-test", clipboard: undefined, vibrate: undefined },
    location: { hash: "", search: "", pathname: "/", href: "http://localhost/" },
    localStorage: undefined,
    speechSynthesis: undefined,
    Document: undefined
  };
  sandbox.globalThis = sandbox;
  sandbox.window = sandbox;
  sandbox.self = sandbox;
  return { sandbox, timers };
}

/**
 * loadModules(["protocol", "reflexes"]) -> the shared UC namespace.
 * Files are evaluated in the order given, which mirrors the <script> order.
 */
export function loadModules(names) {
  const { sandbox } = makeGlobal();
  const context = vm.createContext(sandbox);

  for (const name of names) {
    const file = join(ROOT, "js", `${name}.js`);
    const source = readFileSync(file, "utf8");
    vm.runInContext(source, context, { filename: `js/${name}.js` });
  }
  return sandbox.UC;
}

/** Evaluate an arbitrary file (used for app.js and tools). */
export function loadFile(relativePath, globals = {}) {
  const { sandbox } = makeGlobal();
  Object.assign(sandbox, globals);
  sandbox.globalThis = sandbox;
  sandbox.window = sandbox;
  const context = vm.createContext(sandbox);
  const source = readFileSync(join(ROOT, relativePath), "utf8");
  vm.runInContext(source, context, { filename: relativePath });
  return sandbox;
}

export function readSource(relativePath) {
  return readFileSync(join(ROOT, relativePath), "utf8");
}

export { ROOT };
