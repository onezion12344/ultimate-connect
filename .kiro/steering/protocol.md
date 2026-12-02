# Protocol steering — ULTIMATE CONNECT

Read this before adding a message type, a transport, or a validator branch.
The numbers and shapes here are taken from `js/protocol.js` and must stay in sync
with it. If you change one, change the other in the same commit.

## The envelope

Every message on every transport is exactly this:

```js
{ v: 1, id?: string, room: "ABCD", from: string, to: "*" | limbId,
  type: string, ts: number, payload: object }
```

- `v` must be `1`. Anything else is rejected.
- `room` must match `/^[A-Z]{4}$/`.
- `from` must be a non-empty string ≤ 80 chars.
- `to` is `"*"` for broadcast or a limb id.
- `id` is an optional dedupe key. The same message can arrive twice (two tabs in
  one browser reachable over both BroadcastChannel and WebRTC), so the bus drops a
  repeat id inside a 4 s window.
- `ts` is `Date.now()` at the sender.

## Size limits

```js
MAX_FILE_BYTES = 50 * 1024 * 1024   // 50 MiB, hard cap
CHUNK_BYTES    = 16 * 1024          // 16 KiB per chunk, before base64
MAX_TEXT       = 200000             // clipboard text chars
```

16 KiB is not arbitrary: base64 makes each chunk ≈ 21.8 KB, which stays well
under Safari's 64 KB SCTP message ceiling. Raising it risks a frame the data
channel silently refuses.

## Room codes

Alphabet is `ABCDEFGHJKLMNPQRSTUVWXYZ` — `I` and `O` are removed because they are
read as `1` and `0` when someone says a code out loud or types it from a screen.

## Message types

Namespaced by direction of intent, `noun:verb` for telemetry, `verb:object` for
commands.

| Type | Direction | Payload |
|---|---|---|
| `hello` | limb → brain | `{organ, caps}` |
| `welcome` | brain → limb | `{limbId, organ}` |
| `organ:attach` / `organ:detach` | both | `{organ}` |
| `organ:state` | limb → brain | `{organ, on}` |
| `telemetry:frame` | limb → brain | `{jpeg, brightness, w, h}` |
| `telemetry:mic` | limb → brain | `{level, peak}` |
| `telemetry:motion` | limb → brain | `{x, y, tilt, shake}` |
| `telemetry:vitals` | limb → brain | `{level, charging}` |
| `command:clipboard` | both | `{text, receiptId}` |
| `clipboard:receipt` | both | `{receiptId, ok, mode}` |
| `command:link` | both | `{url}` |
| `command:voice` | brain → limb | `{kind}` |
| `command:pulse` | brain → limb | `{pattern}` |
| `command:ping` / `command:snapshot` | brain → limb | `{}` |
| `file:offer` | both | `{transferId, name, size, chunk}` |
| `file:accept` | both | `{transferId}` |
| `file:chunk` | both | `{transferId, seq, data}` |
| `file:done` | both | `{transferId, size, chunks}` |
| `file:cancel` | both | `{transferId}` |
| `file:receipt` | both | `{transferId, ok, bytes}` |
| `reflex:fire` | brain → limb | `{ruleId, action}` |
| `bye` | limb → brain | `{}` |

Field kinds are validated by `validField`: `num`, `unit` (0–1), `pos`, `index`
(non-negative integer), `id`, `bool`, `organ`, `filename`, `filesize`, `base64`,
`dataUrl`, `url`, `text`, `mode`, `action`, `voiceKind`, `caps`, `pattern`.

## Validation contract

`protocol.validate(msg)` returns `{ok: true, msg}` or `{ok: false, reason}`.
**It never throws.** Inbound data is untrusted: a malformed message is dropped,
counted, and logged at debug level — never allowed to break a listener.

Rules to preserve when extending it:

- Required payload keys are checked strictly; **extra** keys are tolerated, so a
  newer peer can add a field without breaking an older one.
- Every numeric field is bounded. `unit` fields are 0–1, `filesize` ≤ 50 MiB,
  `base64` ≤ the encoded chunk size, `dataUrl` ≤ 400 KB.
- `command:link` only accepts `http(s)`, so a message cannot smuggle a
  `javascript:` URL into a `window.open`.

## Transports

One interface, three implementations:

```js
{ name, start(sink), stop(), send(msg) -> bool, drain() -> Promise, ready() -> bool }
```

- `BroadcastTransport` — same browser, `BroadcastChannel("ultimate-connect:"+room)`.
- `LoopbackTransport` — in-process pair used by the Demo Limb. Delivers
  asynchronously and copies the message, so the sender never observes the
  receiver's side effects inside `send()`.
- `WebRTCTransport` — wraps an `RTCDataChannel`; `drain()` resolves on
  `bufferedamountlow` with a 2 s safety timeout.

## File transfer sequence

```
offer → accept → chunk × N (with drain every 32) → done → receipt
```

The receiver auto-accepts. This is a deliberate product decision: a phone-to-
computer bridge whose receiver must be babysat is not the product. The safety net
is the size check plus a receipt, not an approval prompt.

The receiver verifies `blob.size === offeredSize` before declaring success. On a
mismatch it sends `file:receipt {ok:false}` and both sides show "size mismatch".
Never report a partial transfer as complete.

## Pairing codes

No STUN, no TURN, no signalling server. Non-trickle ICE: each side waits for
gathering to finish (2.5 s cap) so one paste per side is enough.

```
UC1.<base64url(JSON{v:1, k:"offer"|"answer", room, from, sdp})>
```

Two rules that were learned the hard way:

1. **Do not re-encode the SDP.** Strip only `a=ice-options:` lines and trailing
   whitespace. Anything more risks `setRemoteDescription` rejecting the code, and
   a rejected answer is indistinguishable from a network failure to the person
   holding the phone.
2. **`String.indexOf("")` is `0`, not `-1`.** When decoding unpadded base64url,
   indexing past the end returned `0` (a valid `"A"`), which appended a phantom
   NUL byte and broke every real code. Both decoders guard the index explicitly.

The offer carries the room, and the limb adopts it on paste. That is what lets a
phone pair from any starting state, including a stale room in its own URL.

## Adding a transport

Implement the six methods, validate nothing (the bus validates), and never
deliver synchronously into your own `send` call — that turns a wire into a
function call and hides reentrancy bugs that only appear over a real network.
