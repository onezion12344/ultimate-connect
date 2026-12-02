# ULTIMATE CONNECT — Design (V1)

## 1. Shape of the thing

One page, two roles, three transports, one protocol.

```
index.html            brain shell + creature + hand panel + demo limb mount + limb mount
styles.css            lab aesthetic (CRT / operating theatre), responsive, reduced motion
app.js                boot: pick role from location.search, mount Brain or Limb
js/protocol.js        envelope, type registry, payload validators, ids, room codes  [pure]
js/transport.js       Bus + BroadcastChannel / Loopback / WebRTC transports
js/rtc.js             manual offer/answer pairing (no STUN), base64 codec, sdp compaction
js/reflexes.js        evaluate(rules,event,state) + rule data + validation           [pure]
js/organs.js          real device capabilities: eye, ear, arm, voice, pulse
js/hand.js            clipboard + chunked file transfer ledger, and its UI            [pure core]
js/creature.js        SVG state machine: graft, jolt, flash, reach, roar, camera frame
js/audio.js           Web Audio synth: hum, thunder, growl, heartbeat, tone
js/storage.js         namespaced localStorage
js/limb.js            LimbApp — builds its own DOM into any root (page or demo panel)
js/brain.js           BrainApp — limb registry, telemetry, reflexes, hand, pairing, log
js/util.js            DOM + formatting helpers
tools/dev-check.mjs   node --check every js + run the test suite (used by the hook)
tests/*.test.mjs      pure-logic tests, run with `node --test`
```

Classic scripts, execution order fixed by `<script>` order in `index.html`. Every module
attaches to one global namespace `window.UC`. No module system, no bundler.

**Why classic scripts:** the brief forbids a build step and wants `file://` to work; ES
modules are blocked by CORS on `file://`. Tests still reach the pure modules because they
are evaluated inside a `vm` sandbox with a fake global — see §9.

## 2. Roles

`app.js` decides the role from `location.search`:

- `…/index.html` → Brain.
- `…/index.html?limb=1#room=ABCD` → Limb. Hash-first because `window.open` keeps the hash
  when the query is added, and the hash never reaches a server.

The Brain generates the room with `protocol.roomCode()` (alphabet excludes `I`/`O`),
persists it, and writes `#room=CODE` with `history.replaceState`. "OPEN A LIMB" opens
`?limb=1#room=CODE` in a new tab.

## 3. Protocol

```
{v: 1, id?: string, room: "ABCD", from: string, to: "*" | limbId, type: string,
 ts: number, payload: object}
```

`id` is an optional dedupe key (the same message can arrive over two transports in one
browser); it is not part of the original brief envelope, which is honoured exactly.

| type | direction | payload |
|---|---|---|
| `hello` | limb → brain | `{organ, caps, label?}` |
| `welcome` | brain → limb | `{limbId, organ}` |
| `organ:attach` / `organ:detach` | both | `{organ}` |
| `organ:state` | limb → brain | `{organ, on, note?}` |
| `telemetry:frame` | limb → brain | `{jpeg, brightness, w, h}` |
| `telemetry:mic` | limb → brain | `{level, peak}` |
| `telemetry:motion` | limb → brain | `{x, y, tilt, shake}` |
| `telemetry:vitals` | limb → brain | `{level, charging}` |
| `command:clipboard` | both | `{text, receiptId, chars}` |
| `clipboard:receipt` | both | `{receiptId, ok, mode, reason?}` |
| `command:link` | both | `{url}` |
| `command:voice` | brain → limbs | `{kind:"roar"|"speak"|"tone", text?, freq?}` |
| `command:pulse` | brain → limbs | `{pattern:number[]}` |
| `command:ping` | brain → limbs | `{}` |
| `command:snapshot` | brain → eye limb | `{}` |
| `file:offer` | sender → receiver | `{transferId, name, size, mime, chunk}` |
| `file:accept` | receiver → sender | `{transferId}` |
| `file:chunk` | sender → receiver | `{transferId, seq, data(base64)}` |
| `file:done` | sender → receiver | `{transferId, size, chunks}` |
| `file:cancel` | either | `{transferId, reason}` |
| `file:receipt` | receiver → sender | `{transferId, ok, bytes, error?}` |
| `reflex:fire` | brain → limbs | `{ruleId, action}` |
| `bye` | limb → brain | `{}` |

Validation (`protocol.validate`) rejects: non-objects, `v !== 1`, room not `/^[A-Z]{4}$/`,
bad `from`/`to`, unknown type, non-finite `ts`, non-object payload, and a per-type payload
check (string bounds, numeric bounds, base64 prefix, 50 MB file cap). Rejection returns
`{ok:false, reason}` — callers log at debug level and move on. There is no throwing path
for inbound data.

Sizes: `MAX_FILE_BYTES = 50 MiB`, `CHUNK_BYTES = 16 KiB` (base64 ≈ 21.8 KB per chunk,
safely under Safari's 64 KB SCTP message ceiling), `MAX_TEXT = 200 000` chars.

## 4. Transports

```
Bus { room, selfId, transports[], send(msg), onMessage(fn), add(t), remove(t),
      setRoom(room), status(), drain() }
```

`Bus.receive` drops self-messages, foreign rooms, and duplicate ids, then fans out to
subscribers. Subscribers never see an unvalidated message; `BrainApp` and `LimbApp` still
call `protocol.validate` first so each app can log a precise reason.

* **BroadcastTransport** — `BroadcastChannel("ultimate-connect:" + room)`. Synchronous
  postMessage of structured data; `drain()` resolves immediately.
* **LoopbackTransport** — delivers asynchronously (`setTimeout 0`) into a sink. Used by
  the Demo Limb so the demo exercises the real protocol rather than bypassing it.
* **WebRTCTransport** — wraps an open `RTCDataChannel`; JSON in, JSON out; enforces
  `bufferedAmountLowThreshold = 64 KiB` and exposes `drain()` as a promise that resolves
  when the buffer falls below the threshold (2 s safety timeout).

`drain()` is what makes a 50 MB file usable: the sender pumps chunks, awaits `drain()`
every 32 chunks, and yields to the event loop so the progress bar paints.

## 5. Limb lifecycle

```
new ──hello──▶ announcing ──welcome──▶ running ──bye/tab-close──▶ gone
                    │  (retry hello every 2 s, 5 tries)
                    └── time out ──▶ orphaned (UI says "no brain heard")
```

The Brain keeps `limbs: Map<limbId, {id, organ, caps, transport, lastSeen, label}>`,
reaps entries older than 12 s on a 2 s sweep, and derives `organCount` from the map. The
Limb re-announces on `pagehide`/`beforeunload` with `bye` plus `navigator.sendBeacon`
guards (beacon is not used for the channel; the `bye` is best-effort and the timeout is
the real guarantee).

## 6. Hand — clipboard and files

`hand.createLedger({send, onClipboardIn, onFileIn, onUpdate})` owns all transfer state;
the UI is a thin renderer (`hand.mountUI`) so the same panel appears in the Brain, the
Limb page and the Demo Limb panel.

**Clipboard out.** Create receipt `{dir:"out", kind:"clipboard", state:"pending"}` → send
`command:clipboard {text, receiptId}` → wait for `clipboard:receipt`. 4 s without a
receipt marks the row `no receipt (limb may be asleep)`. Receipts are honest: `copied on
the other side`, `copied by hand`, `blocked`, `failed`.

**Clipboard in.** Try `navigator.clipboard.writeText`. Success → receipt `auto`. Failure
→ stash the text in the visible buffer, highlight it, receipt `blocked` with the reason,
and the user's COPY click produces receipt `manual`. `mode` is carried back so the sender
knows whether it was automatic.

**File out.** `file:offer` → wait `file:accept` (receiver auto-accepts, because this is a
phone-to-computer bridge and the download is the point) → chunk pump with `drain()` →
`file:done`. Backpressure + pacing are the only reason this works at 50 MB.

**File in.** On `file:offer`: validate size cap, allocate `{chunks: new Array(count)}`,
reply `file:accept`. On chunk: check `seq` is the next expected value; store. On done:
concatenate into a `Blob`, compare `blob.size` to the offered size, save via an `<a
download>` click, keep the object URL on screen as a manual SAVE link, send
`file:receipt {ok, bytes}`. Mismatch → `ok:false, error:"size mismatch"` and the sender's
receipt says the same. Progress is local on both sides (bytes sent / bytes received); no
extra progress message type is needed.

## 7. WebRTC manual pairing (no STUN, no server)

```
brain: createOffer → setLocalDescription → await iceGatheringState "complete" (2.5 s cap)
       → code = base64url(JSON {k:"offer", v:1, room, from, sdp})
phone: paste code → validate room/kind → setRemoteDescription → createAnswer
       → setLocalDescription → await gather → code = base64url({k:"answer", room, from, sdp})
brain: paste answer → setRemoteDescription → ondatachannel open → attach transport
```

The offerer creates the data channel (`label:"uc"`, ordered); the answerer receives it via
`ondatachannel`. Non-trickle ICE is deliberate: waiting for gathering to finish means one
copy-paste per side instead of a candidate stream. Host candidates (including mDNS
`.local` names) are sufficient on the same LAN. `compactSdp` only strips `a=ice-options:`
lines and trailing whitespace — anything more risks `setRemoteDescription` rejection.

The Limb adopts the offered room on paste, which is what makes the rest of the protocol
work unchanged on the new transport.

## 8. Reflex engine

```js
evaluate(rules, event, state) -> [{ruleId, action, payload}]
```

* `rules` — data only: `{id, label, enabled, trigger:{kind, op, value}, action:{kind, payload}, cooldownMs, when?}`
* `event` — `{kind, value, now}`
* `state` — `{lastFired: {ruleId: ts}, organCount}`

`op ∈ {gt, lt, absGt, eq, every, any}`. `every` matches whenever the cooldown has elapsed
(that is how Heartbeat works). `when:"hasOrgans"` gates Heartbeat on `organCount > 0`.
`payload.side === "auto"` is resolved from the sign of `event.value` (Reach). The function
does not mutate `state`; the caller records `lastFired`. That is what makes it testable
and why the tests assert non-mutation.

Actions: `roar`, `arm`, `glow`, `speak`, `pulse`, `purr`, `flash`, `vibrate`. The Brain
always performs a local fallback (speakers, creature animation) and additionally
broadcasts `reflex:fire` plus the matching `command:voice`/`command:pulse` so limbs act.

## 9. Testing strategy

* `node --check` on every `.js` file — catches syntax errors without a browser.
* `node --test tests/*.test.mjs` — pure modules only (`protocol`, `reflexes`, `hand`
  helpers). The loader in `tests/_load.mjs` reads the classic script and evaluates it in a
  `vm` context with a minimal `globalThis`, so **the files under test are byte-identical to
  the ones the browser loads**. No shadow copies, no duplicated logic.
* Browser checks are manual (`python3 -m http.server 8811`) plus a headless smoke run when
  a browser is available; documented in README.
* `tools/dev-check.mjs` runs both and is wired to `.kiro/hooks/dev-checks.json`
  (`PostFileSave`, matcher `\.js$`).

## 10. Persistence keys

`ultimate-connect:room`, `:rules`, `:custom`, `:assembly`, `:sound`. Values are JSON;
`storage.get` returns the fallback on any parse error. `:assembly` stores only
`{organs: string[], ts}` — it is a memory of the graft, not a claim that a device is
still there, and the UI labels it "remembered" until a live limb replaces it.

## 11. Degradation matrix

| Missing | Behaviour |
|---|---|
| `BroadcastChannel` | pairing panel is the only path; banner says "same-tab demo unavailable" |
| clipboard write | visible COPY buffer, receipt `blocked` |
| `getUserMedia` / denied | glass-eye animation, slider; CLAP button for mic |
| `DeviceOrientation` / denied | pointer pad + arrow keys |
| `speechSynthesis` | Web Audio growl/tone only, log line says "no speech voice" |
| `navigator.vibrate` | creature flash + log line |
| `localStorage` | in-memory store, banner notes "not remembered" |
| WebRTC blocked | copy-paste panel explains, same-browser path still works |

## 12. Decisions and rejected alternatives

* **No QR in V1** — a QR encoder is ~200 lines of Reed–Solomon we would rather spend on the
  bridge; copy-paste codes are one tap on a phone and unambiguous. Documented as such.
* **Full SDP copy-paste over a custom compressed dialect** — a hand-rolled codec that
  mangles SDP is a silent failure mode; base64 of the real SDP is boring and always works.
* **Auto-accept for inbound files** — a phone→computer bridge whose receiver must be
  babysat is not the product. The size check and receipt are the safety net.
* **One organ per limb** — matches the brief, keeps the message routing legible; multiple
  limbs may run the same organ and the Brain uses the freshest telemetry.
* **Demo Limb speaks the real protocol** — a demo that bypasses the transport would not
  prove anything, and this way one tab exercises hello/welcome/telemetry/commands/reflexes.
* **`<script>` order over a loader** — the namespace is assigned at parse time, so no
  init ordering problem, and every file still passes `node --check` on its own.
