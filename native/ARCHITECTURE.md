# Architecture

Two processes, one direction of initiation. The phone can always reach the Mac;
the Mac never opens an inbound connection to the phone. Every feature that looks
like "Mac drives the phone" is a command carried back on a request the phone
started, which is why it works over Tailscale or any network the phone can poll.
The phone side is a foreground service (photo watcher, share target, command
executor); the Mac side is a menu-bar app owning the HTTP server on `:47411`, the
clipboard, the file stores, the registry and the wiki feed.

## The long-poll channel

`GET /v1/clip?rev=N&wait=S` is the spine. The phone sends its revision and how
long it will wait; the Mac parks the request (4 minutes in steady state) and
answers the moment the shared clipboard changes:
`200 {rev, kind, text|image|files, cmd?}`, or `204` on timeout.

- `rev` bumps **only** on a real clipboard change. The Mac's own write goes
  through `noteOwnWrite`, which updates state without bumping `rev`, so the phone
  never re-applies a write it just sent.
- The reply may carry `cmd {id, op, path}` — this one field is the command
  channel. A reply with a command is not a clipboard change.
- **Self-healing.** Each GET has a hard deadline of `wait + 30 s`; a socket
  wedged in `CLOSE_WAIT` never times out, so a worker thread disconnects the live
  connection at the deadline. A 60 s watchdog aborts the connection after six
  minutes with no poll attempt, and the failure transition logs once instead of
  every retry. The runtime payload comes from a 60 s cache refreshed on a helper
  thread, so a wedged model lock cannot freeze the loop.

## Phone → Mac

| Route | Carries |
|---|---|
| `POST /v1/photo` | A new photo; also saved under `~/Pictures/PhoneClip/<day>/` |
| `POST /v1/file` | A shared file. `silent=1` skips the clipboard; `dir=transcripts` routes it to the transcript folder |
| `POST /v1/clip?kind=text\|image` | Clipboard text or an image |
| `POST /v1/sidecar/result?id=` | The answer to a queued command |
| `POST /v1/asr/transcriptions` | An audio chunk for the transcription relay |

Uploads stream to disk; the Mac sends large bodies in 512 KB `FileHandle` chunks.

## The command channel

Commands ride the poll reply and are answered on `/v1/sidecar/result`. Ops:
`list`, `get`, `album`, `exec`, `update`, `push`.

- **Targeting.** A command carries an optional target device id and reaches only a
  poll whose `dev` parameter matches, so an older build still polling cannot
  hijack an `exec` and answer "unknown op". Untargeted commands may be taken by
  any poller; without `?dev=` the daemon picks the newest online phone, falling
  back to any-poller when none is online.
- **Zero retries** on `exec`, `update`, `push`: a resent `exec` could press a key
  twice, a resent `push` would duplicate files. `list`/`get` are idempotent.
- **Sidecar confinement.** Paths stay inside `/storage/emulated/0`; `Android/data`
  and `Android/obb` are never exposed. Full-disk browsing needs the
  `MANAGE_EXTERNAL_STORAGE` toggle, otherwise the sidecar serves a scoped-storage
  view and downloads fail.
- **Updates.** `/v1/update` reports the staged APK's version and size,
  `/v1/update/apk` serves it, and `op=update` submits a PackageInstaller session —
  the system confirmation still needs a tap on the phone.
- **Push.** Files are staged under `rootDir/push/<id>/` and served at
  `GET /v1/push/file?id=&i=` (alphanumeric id, 24 h prune, streamed); the phone
  saves each to the clipboard or to `Download/ZionConnect/` or
  `Documents/ZionConnect/`, per a setting.

## The file clipboard

Both ends hold a file, not a representative. Mac → phone: the Mac state carries
`files:[{name,size,url}]` and serves the bytes at `GET /v1/clip/file?rev=N&i=K`;
the phone downloads each into `filesDir/share` and publishes a multi-item
`ClipData` through its own `ClipProvider`, because only a real content provider
gets the per-recipient grant when another app pastes. Phone → Mac: a batch becomes
one `POST /v1/file?batch` — one clipboard write — and a multi-item clip stays
multi-item. `pushLocalClip` skips Mac-originated URIs and never re-encodes.

## Device registry and presence

The Mac owns `rootDir/devices.json`. Identity rides every request as query
parameters: `dev` (a stable per-device id), `devkind`, `devname`, `caps`, `addr`,
`runtime`. `GET /v1/devices` returns the registry; online means a heartbeat within
eight minutes, and rows sort Mac first, then online, then newest `last_seen`.
API-token callers get the same rows without `addr`/`runtime`.

- Every heartbeat carries `presence=busy|idle&presence_since=<epoch s>`, where
  `busy` means screen on and not on the keyguard. A receiver for screen on/off and
  user-present fires an immediate heartbeat so a flip lands within seconds.
- `GET /v1/presence?dev=&wait=` returns one device's state; with `wait > 0` and
  the device busy it parks until that device reports idle (300 s cap).
- **Probes are not heartbeats.** `recordHeartbeat` ignores a request without
  `devkind`, so browsing a directory cannot keep a dead phone looking online, nor
  redirect an untargeted command to it.

## On-device inference

`LocalApi` serves an OpenAI-compatible listener on `0.0.0.0:8765` from inside the
phone's service process: `/health`, `/v1/models`, `/v1/chat/completions` (text
plus at most one image data URI, non-streaming). Loopback needs no token;
Tailscale `100.64/10` and RFC1918 peers need `Authorization: Bearer <inferToken>`;
anything else gets 403.

The model lives in the app's external files dir, loads on first use and unloads
after ten idle minutes; one request at a time with two queued. CPU is the default
backend: the GPU delegate is opt-in because the GPU path falls back to WebGPU,
which either fails to allocate KV-cache buffers or hangs in engine initialisation
— and a hanging native init cannot be caught. If GPU is on and generation fails,
the backend rebuilds once on CPU for the rest of the run.

## Read-only MCP server

The MCP server runs **on the phone**, not on the Mac, inside the same local HTTP
server that carries inference (`:8765`, `LocalApi`). The Mac app has no MCP code.
It is off by default: `Config.mcpOn` starts false and the Plugins tab row
"MCP / API (read-only)" turns it on. While it is off, `/mcp` and `/v1/phone/*`
answer 404, so a disabled server does not advertise itself.

`POST /mcp` speaks the Streamable HTTP shape, version `2025-06-18` or
`2025-11-25`, with no SSE, no session id, no server-initiated message and no
batch: `initialize` → `notifications/initialized` → `tools/list` → `tools/call`,
plus `ping`. Replies are `application/json` only; `GET` and `DELETE` answer 405.
Any message without an `id` is accepted as a notification and answered 202.

Tools, all read-only and confined to `/storage/emulated/0`:

| Tool | Returns |
|---|---|
| `get_phone_status` | Model, Android and app version, battery, charging, presence, network, whether the clip service runs, whether all-files access is granted |
| `list_files` | A directory listing; directories first, then by name |
| `get_file` | Image ≤ 4 MB inline, UTF-8 text ≤ 256 KB inline, otherwise metadata plus a `download_url` that needs the same header |
| `list_recent_photos` | MediaStore images, newest first; the Mac's own receive folders excluded |
| `get_photo` | Downscaled JPEG (long edge `max_px`, 256–2048) with EXIF date and size, decoded with `inSampleSize` |
| `list_transcripts` | The phone app's own transcription records, newest first |
| `get_transcript` | One transcript's text, capped at 256 KB with a truncated flag |

The same seven calls have a GET-only mirror: `GET /v1/phone/status`, `/files`,
`/file`, `/photos`, `/photo`, `/transcripts`, `/transcript`. `/v1/phone/file` is
the one route that owns its thread for the whole transfer.

**Access rules.** An API token separate from the inference token is required from
every source, loopback included — another app on the phone must not read the
owner's files just because it shares the device. The token is 32 `SecureRandom`
bytes hex encoded, and it is compared in constant time (`MessageDigest.isEqual`).
A missing or wrong token is 403 **without** `WWW-Authenticate`, because a 401
challenge sends Claude Code and Codex into OAuth discovery this static-token
server has none of. Peers are classified before that: loopback, Tailscale
(`100.64/10`) and RFC1918 are served, anything else gets `403 source_forbidden`,
and an `Origin` header that is present but not allowed gets
`403 origin_forbidden`.

**Confinement.** `PhoneFiles` reuses the sidecar's rules: everything resolves
inside `/storage/emulated/0`, `..` is refused before canonicalisation, a symlink
resolving outside the root is refused, and `Android/data` and `Android/obb` are
hidden from both listing and direct access. Nothing writes, deletes or executes.

**Deliberately absent:** SMS and one-time codes, contacts, call log,
notifications, screen content and `exec`. There is also **no clipboard tool** —
Android 13 and later forbid background clipboard reads, so the clipboard stays
the Quick Settings tile's deliberate tap, never an MCP call.

**Load shape.** Every call runs off the HTTP thread on a fixed pool with at most
two in flight, under a 20 s cap, and replies are capped at 8 MB. A third
concurrent call gets a `busy` result rather than queueing without limit, and any
failure from a tool — including OOM — becomes an `isError` result rather than a
dead pool thread.

## Wiki feed

The Mac app is the only writer of the personal wiki, through a stable feed under
`rootDir/wiki/`: `feed.jsonl` (append-only, one record per accepted upload),
`heartbeat.json` (replaced every five minutes and after every record) and
`state.json` (survives restarts). A stale heartbeat means the app is not running,
never that the day was empty. Consumers keep a cursor on `seq`; a different
`feed` id means the feed was recreated and the cursor must reset.

Privacy rules, enforced by the writer and its test: photos carry no file name and
no path (day, extension, byte count, hash only); transcripts and observations
carry a preview capped at 200 characters with code-shaped numbers redacted, the
full text staying in the receive folder; received files carry only the relative
path the owner approved; device identity, addresses, capabilities, runtime
payloads and SMS/OTP text are never feed fields.

## Platform limits worth knowing before changing things

- **Android 13+ forbids background clipboard reads.** The system logs `Denying
  clipboard access`; an accessibility service sees the focused window's text, not
  the system clipboard, and a legacy target SDK does not exempt the policy. Phone
  → Mac clipboard is the tile, never automatic.
- **OTA only installs over the same signing key.** A swapped keystore makes the
  update fail with an install mismatch.
- **ColorOS.** Autostart must be toggled by hand (adb cannot reach it). `appops
  set` and `pm grant` are refused to the adb shell, so the all-files grant only
  comes from the Settings toggle — verify the sidecar behaviourally, never by
  reading appops. Shizuku's service can outlive a frozen manager app: the first
  bind after a freeze may time out and succeed on retry, and permission monitoring
  must be disabled or its grant dialog never appears.
- **The Mac app is ad-hoc signed.** Launching from a sandboxed shell fails with
  `-10825`; the LaunchAgent is the reliable start path. The "start at login"
  toggle only writes the plist — never bootstrap or bootout, because bootout
  kills the running process and bootstrap starts a second instance.
- **Photo cursor is `(DATE_ADDED, _ID)`.** Never compare `DATE_ADDED` alone: it
  has second granularity and a burst of photos would be skipped forever.
