# OneZion Connect — read-only API and MCP endpoint

The macOS app serves a **read-only** HTTP API and a **read-only MCP server** for
programs and agents on the same Mac or tailnet. Writes are deliberately absent:
nothing in this API can change the clipboard, send or delete files, run a
command, rename a device, index the album or update the phone.

## Tokens

Two secrets exist and are not interchangeable:

| Secret | Config key | Accepted on |
|---|---|---|
| Phone pairing token | `token` | Every existing phone route (`X-PhoneClip-Token` header or `?token=`). **Never** on `/mcp`. |
| API token | `api_token` | `POST /mcp` and the read-only GET list below, as `Authorization: Bearer …`. Nothing else. |

- The API token is generated on first launch (32 random bytes from the system
  CSPRNG, hex-encoded) and stored in
  `~/Library/Application Support/PhoneClip/config.json`.
- Menu bar: **复制 MCP 配置** copies a ready-to-paste client entry;
  **重新生成 API Token** asks for confirmation and rotates it. Old API tokens
  are refused from the next request on. The phone pairing token is untouched.
- An API-token request on any route outside the allowlist gets
  `403 {"ok":false,"error":"read-only token"}`. API-token requests never act as
  a device heartbeat and never receive sidecar commands.

Set the token in your shell for the examples below:

```bash
export ONEZION_API_TOKEN='<paste the token from the menu>'
export ONEZION_BASE='http://127.0.0.1:47411'
```

## Read-only REST endpoints

All responses are JSON. Every route below is a `GET` and accepts the API token.

### `GET /v1/ping`

```bash
curl -s -H "Authorization: Bearer $ONEZION_API_TOKEN" "$ONEZION_BASE/v1/ping"
```

```json
{"ok": true}
```

### `GET /v1/devices`

Registry rows for the Mac and every paired device. For API callers `addr` and
the raw `runtime` blob are omitted; `id`, `kind`, `name`, `online`,
`last_seen`, `caps` and `presence` remain. The phone token's response is
unchanged and still carries `addr`/`runtime`.

```bash
curl -s -H "Authorization: Bearer $ONEZION_API_TOKEN" "$ONEZION_BASE/v1/devices"
```

```json
{
  "ok": true,
  "now": 1790000000,
  "devices": [
    {"id": "phone-1a2b3c4d", "kind": "phone", "name": "Pixel",
     "online": true, "last_seen": 1790000000,
     "caps": ["clipboard", "photos", "files", "inference"],
     "presence": {"state": "idle", "since": 1789999000}},
    {"id": "mac-9f8e7d6c", "kind": "mac", "name": "Studio",
     "online": true, "last_seen": 1790000000,
     "caps": ["clipboard", "files", "index", "album"]}
  ]
}
```

### `GET /v1/presence?dev=<id>&wait=<seconds>`

Owner presence for one device. `state` is `busy`, `idle` or `unknown`. With
`wait > 0` and the device currently `busy`, the request parks until it reports
`idle` or the wait expires (capped at 300 s). Without `dev`, the newest online
phone is used.

```bash
curl -s -H "Authorization: Bearer $ONEZION_API_TOKEN" \
  "$ONEZION_BASE/v1/presence?dev=phone-1a2b3c4d&wait=60"
```

```json
{"ok": true, "dev": "phone-1a2b3c4d", "state": "idle",
 "since": 1789999000, "waited_ms": 1234, "timed_out": false}
```

### `GET /v1/album/search?q=<words>&limit=<n>`

Search the Mac-side photo index built from phone thumbnails (on-device OCR,
Vision labels, face count). `limit` is capped at 200.

```bash
curl -s -H "Authorization: Bearer $ONEZION_API_TOKEN" \
  "$ONEZION_BASE/v1/album/search?q=beach&limit=20"
```

```json
{
  "ok": true, "query": "beach", "count": 1,
  "results": [
    {"path": "/sdcard/DCIM/Camera/beach.jpg", "name": "beach.jpg",
     "text": "", "labels": ["beach", "seashore"], "faces": 0,
     "width": 256, "height": 192}
  ]
}
```

### `GET /v1/album/stats`

```json
{"ok": true, "indexed": 42}
```

### `GET /v1/sidecar/probe?path=<dir>&dev=<id>`

List a directory on the phone through the sidecar (the phone confines paths to
shared storage, `/storage/emulated/0`). `dev` defaults to the newest online
phone. The reply is the phone's list result:

```json
{"ok": true, "path": "/sdcard/DCIM/Camera",
 "entries": [{"name": "IMG_0001.jpg", "dir": false, "size": 123456, "mtime": 1790000000}]}
```

### `GET /v1/sidecar/get?path=<file>&dev=<id>`

Download one phone file to the Mac. The phone uploads it into the app's files
folder (`~/Downloads/PhoneClip` in production); the reply names the saved file:

```json
{"ok": true, "name": "IMG_0001.jpg", "size": 123456}
```

### `GET /v1/clipboard`

The current shared clipboard, without long-polling, without a heartbeat and
without delivering commands. Text is capped at 64 KB (`truncated:true` when
cut). File entries carry only name and size — fetch the bytes from the Mac's
files folder.

```bash
curl -s -H "Authorization: Bearer $ONEZION_API_TOKEN" "$ONEZION_BASE/v1/clipboard"
```

```json
{"ok": true, "rev": 12, "kind": "text", "text": "hello"}
```

```json
{"ok": true, "rev": 13, "kind": "file",
 "files": [{"name": "report.pdf", "size": 182734}]}
```

```json
{"ok": true, "rev": 14, "kind": "image",
 "image": {"bytes": 48213, "content_type": "image/png"}}
```

### `GET /v1/clipboard/image`

The current clipboard image bytes (`Content-Type: image/png` or
`image/jpeg`). `404` when the clipboard holds no image.

## MCP endpoint

`POST /mcp` speaks the legacy Streamable HTTP shape used by Claude Code's v1
runtime and by Codex: `initialize` → `notifications/initialized` → `tools/list`
→ `tools/call`, plus `ping`. Responses are `application/json`; there is no SSE
stream, no session id and no server-initiated message. `GET`/`DELETE /mcp`
answer `405` with `Allow: POST`. A JSON-RPC batch (array) is refused with HTTP
`400` and error `-32600`.

Authentication is the API token only:

```
Authorization: Bearer $ONEZION_API_TOKEN
```

A missing or bad token is `403` with a JSON body and **no**
`WWW-Authenticate` header, so clients do not start OAuth discovery. The phone
pairing token is refused on `/mcp`. An `Origin` header that is present but not
loopback (`http(s)://localhost`, `127.0.0.1`, `[::1]`, any port) is refused
with `403`.

### Claude Code

```bash
claude mcp add --transport http onezion-connect http://127.0.0.1:47411/mcp \
  --header "Authorization: Bearer $ONEZION_API_TOKEN"
```

The menu item **复制 MCP 配置** copies the equivalent JSON:

```json
{"headers":{"Authorization":"Bearer <api token>"},"type":"http",
 "url":"http://127.0.0.1:47411/mcp"}
```

### Codex

```toml
[mcp_servers.onezion-connect]
url = "http://127.0.0.1:47411/mcp"
bearer_token_env_var = "ONEZION_API_TOKEN"
```

### Tools

Every tool is annotated `readOnlyHint:true`, `destructiveHint:false`,
`idempotentHint:true`, `openWorldHint:false`, takes a closed JSON object
(`additionalProperties:false`) and returns `structuredContent` plus the same
JSON as a text content block. A tool failure (phone offline, timeout) is a
result with `isError:true`, not a JSON-RPC error.

| Tool | Arguments | Returns |
|---|---|---|
| `list_devices` | — | Device rows as `GET /v1/devices` (no `addr`/`runtime`), newest online phone first |
| `get_presence` | `dev?` string, `wait_s?` int 0–300 | Same as `GET /v1/presence` |
| `search_photos` | `query` string (required), `limit?` 1–50 (default 20) | `path`, `name`, `labels`, `text`, `faces`, `width`, `height` |
| `list_phone_files` | `path?` (default `/sdcard`), `dev?` | The phone's sidecar list result, capped at 2000 entries with `truncated:true` and `total` when cut |
| `get_phone_file` | `path` (required), `dev?` | Mac-side saved `path`, `size`, `mime` for the copy that just landed; images ≤ 4 MB inlined as `image` content, UTF-8 text ≤ 256 KB inlined as `text` content |
| `get_clipboard` | — | As `GET /v1/clipboard`; an image ≤ 4 MB is also inlined as `image` content |

Both phone tools fail fast (`isError`) when the registry shows the named device
offline or no phone online, instead of spending the sidecar timeout; the
105-second budget is only used for a phone the registry shows online.

`initialize` echoes the client's `protocolVersion` when it is `2025-06-18` or
`2025-11-25`, and otherwise answers `2025-11-25`. Any JSON-RPC message with no
`id` member is treated as a notification and answered `202` with an empty body.

## Other machines on the tailnet

The listener accepts loopback, Tailscale (`100.64/10`) and RFC1918 peers. From
another machine on the tailnet, replace the host:

```
http://<mac-tailscale-name>:47411/mcp
```

or use the Mac's Tailscale IP (`http://100.x.y.z:47411/mcp`). The menu's
**复制 MCP 配置** snippet points at `127.0.0.1`, which only works on the Mac
itself; edit the host for other machines. Keep the token in a header or an
environment variable, never in a URL.

## Deliberately not exposed

The API token cannot reach any route that writes or controls a device:

- `POST /v1/clip` (set the clipboard), `GET /v1/clip` (the phone long-poll that
  delivers sidecar commands), `/v1/clip/image`, `/v1/clip/file`
- `POST /v1/photo`, `POST /v1/file` (uploads)
- `POST /v1/sidecar/exec` (run a command on the phone),
  `POST /v1/sidecar/result`
- `POST /v1/album/index` (ask the phone to upload thumbnails)
- `POST /v1/devices/update`, `POST /v1/devices/remove`
- `GET /v1/update`, `GET /v1/update/apk`, the phone-update trigger
- `GET /v1/push/file`, `POST /v1/asr/transcriptions`, `/v1/patrol/*`

Those continue to require the phone pairing token exactly as before. There is
no MCP tool for any of them, and no SMS/OTP content is exposed anywhere.
