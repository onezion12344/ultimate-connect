# Tech steering — ULTIMATE CONNECT

Read this before adding a file, a dependency, or a command. It records the stack and the
rules that keep it that stack, so no change quietly introduces a build step.

## Browser code

- **Plain ES5-style JavaScript.** `var`, `function`, `prototype`. No `let`, no `const`, no
  arrow functions, no template literals. The code also runs from `file://` and in a `vm`
  sandbox in the tests, and ES5 needs no translation in either.
- **Every file is an IIFE on one namespace.** `(function (global) { ... })(window)` with
  `var UC = (global.UC = global.UC || {});` at the top. Nothing assigns a bare global.
  Load order is the dependency order in `index.html`; there is no import graph.
- **Classic `<script>` tags, in a fixed order.** ES modules are blocked by CORS on
  `file://`. Do not convert a file to a module. The tests load these exact files, so the
  code under test is byte-identical to the code the browser runs.
- **Pure where it can be pure.** `protocol.js`, `transport.js`, `reflexes.js` and the
  ledger in `hand.js` take arguments and return values and touch no DOM, so Node tests
  them directly. A new rule or validator branch belongs there, not in a click handler.

## No build, no dependencies, no CDN

- No bundler, no transpiler, no runtime package manager. `package.json` carries test
  scripts only and has no `dependencies`.
- No third-party request at runtime: no CDN script, no web font, no remote image, no
  analytics. Sound is Web Audio synthesis; art is SVG and CSS in this repo.
- **Vendored code is the only exception, and it carries company.** A third-party file may
  live only under `js/vendor/`, with its licence in `js/vendor/<name>.LICENSE` and a
  header comment naming version and source URL. Nothing vendored may make its own request.

## Tests and tools

- **Node ≥ 18, for tests and tooling only.** Unit tests use the built-in `node:test` and
  `node:assert`; there is no framework to install. Browser code must not assume a Node API.
- **Browser suites drive real headless Chrome over the DevTools Protocol** — raw
  `--remote-debugging-port` WebSocket, no Puppeteer — and assert on what the page does:
  console errors, DOM state, receipts, the `role="status"` pairing region. They need Chrome
  and the app served over HTTP.
- A new pure function gets a unit test. A new browser behaviour gets an assertion in
  `tests/smoke.mjs` or `tests/pairing.mjs` — not a claim in a document.

## Presentation

- **Design tokens live in `:root` in `styles.css`** and nowhere else. A colour in a rule is
  a `var(--…)`; a literal hex outside `:root` is a bug unless it is inside the SVG in
  `index.html`. Add a token rather than a fourth grey.
- **WCAG AA.** Body text ≥ 4.5:1 against its ground, large text and UI borders ≥ 3:1.
  `--ink-3` is for labels only, never for content the operator must act on. Every control
  is keyboard reachable, has a visible `:focus-visible` ring in `--accent`, and a name.
- **Reduced motion is honoured everywhere.** Every animation sits behind
  `@media (prefers-reduced-motion: reduce)`, and every creature verb in `creature.js`
  applies the state and skips the animation. Motion never carries information alone.

## The four commands

```bash
npm run serve         # static server on :8811, threaded, raised backlog
npm test              # unit tests: protocol, reflexes, hand (node:test)
npm run test:smoke    # headless Chrome: boot, pair tabs, clipboard receipt, IT'S ALIVE
npm run test:pairing  # two isolated profiles, so only WebRTC can carry the link
```

`node tools/dev-check.mjs` is the gate the hooks call: syntax-check every file, then run
the unit tests. Hooks read its exit code, so it must stay 0 on a clean tree.
