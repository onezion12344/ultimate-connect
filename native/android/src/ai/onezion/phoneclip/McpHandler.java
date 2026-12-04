package ai.onezion.phoneclip;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Read-only MCP server (legacy 2025-06-18 / 2025-11-25 Streamable HTTP shape)
 * and the GET-only /v1/phone REST mirror.
 *
 * Pure Java: the Android work sits behind {@link Backend}, so the JSON-RPC
 * shape, auth, path rules, caps and concurrency are host-tested. Replies are
 * application/json only; there is no SSE, no session and no server-initiated
 * request. The token is required from every peer, loopback included.
 */
final class McpHandler {
    static final String SERVER_NAME = "onezion-connect-phone";
    static final String V_2025_06_18 = "2025-06-18";
    static final String V_2025_11_25 = "2025-11-25";
    static final String DEFAULT_VERSION = V_2025_11_25;
    static final int MAX_REPLY_BYTES = 8 * 1024 * 1024;
    static final long TOOL_TIMEOUT_MS = 20_000L;
    static final int MAX_CONCURRENT = 2;
    static final int MAX_JSON_DEPTH = 64;

    static final String INSTRUCTIONS =
            "This server gives read-only access to one Android phone over a private "
            + "network (Tailscale or LAN). It can read phone status, files under "
            + "/storage/emulated/0, recent photos, and the phone's own transcripts. "
            + "Nothing can be written, deleted, or executed, and Android/data and "
            + "Android/obb are hidden. There is no clipboard tool because Android 13 "
            + "and later forbid background clipboard reads. SMS, one-time codes, "
            + "contacts, call logs, and screen content are never exposed. The "
            + "owner can switch on a filtered, in-memory notification list "
            + "(list_recent_notifications); it excludes any message with a "
            + "verification code. Every request needs the API token; rotate it in "
            + "the phone's plugins tab.";

    interface Gate {
        boolean enabled();

        String token();
    }

    static final class FilePayload {
        JSONObject json;
        JSONArray leading;
    }

    static final class ImagePayload {
        JSONObject json;
        byte[] jpeg;
    }

    static final class StreamPayload {
        File file;
        String mime;
        long size;
    }

    interface Backend {
        JSONObject status() throws Exception;

        JSONObject listFiles(String path, int limit) throws Exception;

        FilePayload file(String path) throws Exception;

        JSONObject listPhotos(int limit, long since) throws Exception;

        ImagePayload photo(String path, int maxPx) throws Exception;

        JSONObject listTranscripts(int limit) throws Exception;

        JSONObject transcript(String id) throws Exception;

        JSONObject listNotifications(int limit) throws Exception;

        StreamPayload stream(String path) throws Exception;
    }

    private interface Task<T> {
        T run() throws Exception;
    }

    static final class BadArgs extends Exception {
        BadArgs(String message) { super(message); }
    }

    static final class BusyException extends Exception {
        BusyException() { super("busy"); }
    }

    static final class Outcome {
        final JSONObject structured;
        final JSONArray leading;

        Outcome(JSONObject structured, JSONArray leading) {
            this.structured = structured;
            this.leading = leading;
        }

        static Outcome of(JSONObject structured) {
            return new Outcome(structured, null);
        }

        JSONObject toResult() throws JSONException {
            JSONArray content = new JSONArray();
            if (leading != null) {
                for (int i = 0; i < leading.length(); i++) content.put(leading.get(i));
            }
            content.put(new JSONObject().put("type", "text")
                    .put("text", structured.toString()));
            return new JSONObject()
                    .put("content", content)
                    .put("structuredContent", structured)
                    .put("isError", false);
        }
    }

    private final Gate gate;
    private final Backend backend;
    private final String version;
    private final ExecutorService workers;
    private final Semaphore slots = new Semaphore(MAX_CONCURRENT);
    private volatile long timeoutMs = TOOL_TIMEOUT_MS;

    McpHandler(Gate gate, Backend backend, String version) {
        this.gate = gate;
        this.backend = backend;
        this.version = version == null ? "" : version;
        this.workers = Executors.newFixedThreadPool(MAX_CONCURRENT, r -> {
            Thread t = new Thread(r, "mcp-tool");
            t.setDaemon(true);
            return t;
        });
    }

    boolean enabled() {
        return gate != null && gate.enabled();
    }

    void close() {
        workers.shutdownNow();
    }

    void setTimeoutMsForTest(long ms) {
        timeoutMs = ms;
    }

    LocalApi.HttpResponse handle(LocalApi.HttpRequest req) {
        String path = stripQuery(req.path);
        if (!enabled()) return error(404, "not_found", "未知路径");
        NetPolicy.Source source = NetPolicy.classify(req.peer);
        if (source == NetPolicy.Source.PUBLIC) {
            return error(403, "source_forbidden", "仅允许本机或私有网络访问");
        }
        String origin = req.headers.get("origin");
        if (origin != null && !originAllowed(origin)) {
            return error(403, "origin_forbidden", "Origin 不被允许");
        }
        if (!ApiToken.matches(NetPolicy.bearer(req.headers), gate.token())) {
            // 403 with no WWW-Authenticate: a 401 challenge sends Claude Code and
            // Codex into OAuth discovery, which this static-token server has none of.
            return error(403, "unauthorized", "缺少或错误的 API token");
        }
        if ("/mcp".equals(path)) return mcp(req);
        if ("/v1/phone".equals(path) || path.startsWith("/v1/phone/")) {
            return rest(req, path);
        }
        return error(404, "not_found", "未知路径");
    }

    // ---- MCP transport ------------------------------------------------------

    private LocalApi.HttpResponse mcp(LocalApi.HttpRequest req) {
        if (!"POST".equals(req.method)) {
            LocalApi.HttpResponse h = error(405, "method_not_allowed", "只支持 POST");
            h.headers.put("Allow", "POST");
            return h;
        }
        if (!acceptOk(req.headers.get("accept"))) {
            return error(406, "not_acceptable", "只返回 application/json");
        }
        String raw = new String(req.body, StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) return rpcError(400, null, -32700, "Parse error");
        if (raw.startsWith("[")) {
            return rpcError(400, null, -32600, "JSON-RPC batches are not supported");
        }
        if (!depthOk(raw, MAX_JSON_DEPTH)) {
            return rpcError(400, null, -32600, "JSON nesting is too deep");
        }
        JSONObject msg;
        try {
            msg = new JSONObject(raw);
        } catch (JSONException e) {
            return rpcError(400, null, -32700, "Parse error");
        }
        // Any message without an id member is a notification, whatever its method.
        if (!msg.has("id")) return new LocalApi.HttpResponse(202, new byte[0]);

        Object id = msg.opt("id");
        String method = msg.optString("method", "");
        JSONObject params = msg.optJSONObject("params");
        if (method.isEmpty()) return rpcError(200, id, -32600, "Invalid Request");
        try {
            switch (method) {
                case "initialize":
                    return rpcResult(id, initialize(params));
                case "tools/list":
                    return rpcResult(id, new JSONObject().put("tools", toolList()));
                case "tools/call":
                    return toolsCall(id, params);
                case "ping":
                    return rpcResult(id, new JSONObject());
                default:
                    return rpcError(200, id, -32601, "Method not found: " + method);
            }
        } catch (JSONException e) {
            return rpcError(200, id, -32603, "Internal error");
        }
    }

    private JSONObject initialize(JSONObject params) throws JSONException {
        String requested = params == null ? "" : params.optString("protocolVersion", "");
        String negotiated = (V_2025_06_18.equals(requested) || V_2025_11_25.equals(requested))
                ? requested : DEFAULT_VERSION;
        JSONObject result = new JSONObject();
        result.put("protocolVersion", negotiated);
        result.put("capabilities", new JSONObject().put("tools",
                new JSONObject().put("listChanged", false)));
        result.put("serverInfo", new JSONObject()
                .put("name", SERVER_NAME).put("version", version));
        result.put("instructions", INSTRUCTIONS);
        return result;
    }

    private LocalApi.HttpResponse toolsCall(Object id, JSONObject params)
            throws JSONException {
        if (params == null) return rpcError(200, id, -32602, "params required");
        String name = params.optString("name", "");
        if (name.isEmpty()) return rpcError(200, id, -32602, "tool name required");
        JSONObject args = params.optJSONObject("arguments");
        if (args == null) {
            if (params.has("arguments") && !params.isNull("arguments")) {
                return rpcError(200, id, -32602, "arguments must be an object");
            }
            args = new JSONObject();
        }
        try {
            Outcome out;
            switch (name) {
                case "get_phone_status": {
                    only(args);
                    out = run(() -> Outcome.of(backend.status()));
                    break;
                }
                case "list_files": {
                    only(args, "path", "limit");
                    String path = str(args, "path", "/sdcard", true);
                    int limit = integer(args, "limit", 500, 1, 2000);
                    out = run(() -> Outcome.of(backend.listFiles(path, limit)));
                    break;
                }
                case "get_file": {
                    only(args, "path");
                    String path = str(args, "path", null, false);
                    out = run(() -> {
                        FilePayload payload = backend.file(path);
                        return new Outcome(payload.json, payload.leading);
                    });
                    break;
                }
                case "list_recent_photos": {
                    only(args, "limit", "since");
                    int limit = integer(args, "limit", 50, 1, 200);
                    long since = nonNegativeLong(args, "since", 0);
                    out = run(() -> Outcome.of(backend.listPhotos(limit, since)));
                    break;
                }
                case "get_photo": {
                    only(args, "path", "max_px");
                    String path = str(args, "path", null, false);
                    int maxPx = integer(args, "max_px", 1024, 256, 2048);
                    out = run(() -> {
                        ImagePayload payload = backend.photo(path, maxPx);
                        JSONArray leading = new JSONArray();
                        leading.put(new JSONObject()
                                .put("type", "image")
                                .put("data", Base64.getEncoder().encodeToString(payload.jpeg))
                                .put("mimeType", "image/jpeg"));
                        return new Outcome(payload.json, leading);
                    });
                    break;
                }
                case "list_transcripts": {
                    only(args, "limit");
                    int limit = integer(args, "limit", 20, 1, 100);
                    out = run(() -> Outcome.of(backend.listTranscripts(limit)));
                    break;
                }
                case "get_transcript": {
                    only(args, "id");
                    String transcriptId = str(args, "id", null, false);
                    out = run(() -> Outcome.of(backend.transcript(transcriptId)));
                    break;
                }
                case "list_recent_notifications": {
                    only(args, "limit");
                    int limit = integer(args, "limit", 20, 1, 50);
                    out = run(() -> Outcome.of(backend.listNotifications(limit)));
                    break;
                }
                default:
                    return rpcError(200, id, -32602, "unknown tool: " + name);
            }
            JSONObject result = out.toResult();
            if (result.toString().getBytes(StandardCharsets.UTF_8).length > MAX_REPLY_BYTES) {
                return rpcResult(id, toolError("reply exceeds 8 MB"));
            }
            return rpcResult(id, result);
        } catch (BadArgs e) {
            return rpcError(200, id, -32602, e.getMessage());
        } catch (BusyException e) {
            return safeToolError(id, "busy: two calls are already running; retry shortly");
        } catch (TimeoutException e) {
            return safeToolError(id, messageOf(e));
        } catch (Throwable t) {
            // OOM, StackOverflowError or anything else from a tool must become an
            // isError result, never a dead pool thread.
            return safeToolError(id, messageOf(t));
        }
    }

    private <T> T run(Task<T> task) throws Exception {
        if (!slots.tryAcquire()) throw new BusyException();
        // The slot belongs to the WORK, not to the caller. A task stuck in
        // uninterruptible I/O keeps its slot, so later calls get the specified
        // "busy" instead of piling onto the pool.
        final java.util.concurrent.atomic.AtomicBoolean started =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        Future<T> future;
        try {
            future = workers.submit(() -> {
                started.set(true);
                try {
                    return task.run();
                } finally {
                    slots.release();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            slots.release();
            throw e;
        }
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            if (!started.get()) slots.release();
            throw new TimeoutException("timed out after " + (timeoutMs / 1000) + " s");
        } catch (InterruptedException e) {
            future.cancel(true);
            if (!started.get()) slots.release();
            Thread.currentThread().interrupt();
            throw new InterruptedException("interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new Exception(cause);
        }
    }

    // ---- REST mirror --------------------------------------------------------

    private LocalApi.HttpResponse rest(LocalApi.HttpRequest req, String path) {
        if (!"GET".equals(req.method)) {
            LocalApi.HttpResponse h = error(405, "method_not_allowed", "只支持 GET");
            h.headers.put("Allow", "GET");
            return h;
        }
        Map<String, String> q = query(req.path);
        try {
            switch (path) {
                case "/v1/phone/status":
                    return jsonResponse(run(backend::status));
                case "/v1/phone/files": {
                    String p = q.containsKey("path") ? q.get("path") : "/sdcard";
                    int limit = restInt(q, "limit", 500, 1, 2000);
                    return jsonResponse(run(() -> backend.listFiles(p, limit)));
                }
                case "/v1/phone/file": {
                    String p = required(q, "path");
                    StreamPayload payload = run(() -> backend.stream(p));
                    return LocalApi.HttpResponse.stream(payload.file, payload.mime);
                }
                case "/v1/phone/photos": {
                    int limit = restInt(q, "limit", 50, 1, 200);
                    long since = restLong(q, "since", 0);
                    return jsonResponse(run(() -> backend.listPhotos(limit, since)));
                }
                case "/v1/phone/photo": {
                    String p = required(q, "path");
                    int maxPx = restInt(q, "max_px", 1024, 256, 2048);
                    ImagePayload payload = run(() -> backend.photo(p, maxPx));
                    return LocalApi.HttpResponse.bytes(200, payload.jpeg, "image/jpeg");
                }
                case "/v1/phone/transcripts": {
                    int limit = restInt(q, "limit", 20, 1, 100);
                    return jsonResponse(run(() -> backend.listTranscripts(limit)));
                }
                case "/v1/phone/transcript": {
                    String id = required(q, "id");
                    return jsonResponse(run(() -> backend.transcript(id)));
                }
                default:
                    return error(404, "not_found", "未知路径");
            }
        } catch (BadArgs e) {
            return error(400, "invalid_request", e.getMessage());
        } catch (PhoneFiles.Denied e) {
            return error(403, "path_forbidden", e.getMessage());
        } catch (FileNotFoundException e) {
            return error(404, "not_found", messageOf(e));
        } catch (BusyException e) {
            return error(503, "busy", "两次调用正在运行，请稍后重试");
        } catch (TimeoutException e) {
            return error(504, "timeout", messageOf(e));
        } catch (Exception e) {
            return error(500, "internal_error", messageOf(e));
        }
    }

    private static String required(Map<String, String> q, String name) throws BadArgs {
        String v = q.get(name);
        if (v == null || v.trim().isEmpty()) throw new BadArgs(name + " is required");
        return v;
    }

    private static int restInt(Map<String, String> q, String name, int def, int min, int max)
            throws BadArgs {
        String v = q.get(name);
        if (v == null || v.isEmpty()) return def;
        int parsed;
        try {
            parsed = Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new BadArgs(name + " must be an integer");
        }
        if (parsed < min || parsed > max) {
            throw new BadArgs(name + " must be between " + min + " and " + max);
        }
        return parsed;
    }

    private static long restLong(Map<String, String> q, String name, long def)
            throws BadArgs {
        String v = q.get(name);
        if (v == null || v.isEmpty()) return def;
        long parsed;
        try {
            parsed = Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw new BadArgs(name + " must be an integer");
        }
        if (parsed < 0) throw new BadArgs(name + " must not be negative");
        return parsed;
    }

    // ---- arguments ----------------------------------------------------------

    private static void only(JSONObject args, String... allowed) throws BadArgs {
        Iterator<String> keys = args.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            boolean ok = false;
            for (String a : allowed) {
                if (a.equals(key)) {
                    ok = true;
                    break;
                }
            }
            if (!ok) throw new BadArgs("unknown argument: " + key);
        }
    }

    private static String str(JSONObject args, String name, String def, boolean useDefault)
            throws BadArgs {
        if (!args.has(name)) {
            if (useDefault) return def;
            throw new BadArgs(name + " is required");
        }
        Object value = args.opt(name);
        if (!(value instanceof String)) throw new BadArgs(name + " must be a string");
        String s = ((String) value).trim();
        if (s.isEmpty()) {
            if (useDefault) return def;
            throw new BadArgs(name + " must not be empty");
        }
        return s;
    }

    private static int integer(JSONObject args, String name, int def, int min, int max)
            throws BadArgs {
        if (!args.has(name)) return def;
        long value = whole(args.opt(name), name);
        if (value < min || value > max) {
            throw new BadArgs(name + " must be between " + min + " and " + max);
        }
        return (int) value;
    }

    private static long nonNegativeLong(JSONObject args, String name, long def)
            throws BadArgs {
        if (!args.has(name)) return def;
        long value = whole(args.opt(name), name);
        if (value < 0) throw new BadArgs(name + " must not be negative");
        return value;
    }

    private static long whole(Object value, String name) throws BadArgs {
        if (!(value instanceof Number)) throw new BadArgs(name + " must be an integer");
        double d = ((Number) value).doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) {
            throw new BadArgs(name + " must be an integer");
        }
        return ((Number) value).longValue();
    }

    // ---- JSON-RPC and HTTP helpers -----------------------------------------

    private static LocalApi.HttpResponse rpcResult(Object id, JSONObject result)
            throws JSONException {
        JSONObject o = new JSONObject();
        o.put("jsonrpc", "2.0");
        o.put("id", id == null ? JSONObject.NULL : id);
        o.put("result", result);
        return LocalApi.HttpResponse.json(200, o.toString());
    }

    private static LocalApi.HttpResponse rpcError(int http, Object id, int code, String message) {
        try {
            JSONObject o = new JSONObject();
            o.put("jsonrpc", "2.0");
            o.put("id", id == null ? JSONObject.NULL : id);
            o.put("error", new JSONObject().put("code", code).put("message", message));
            return LocalApi.HttpResponse.json(http, o.toString());
        } catch (JSONException e) {
            return error(http, "internal_error", message);
        }
    }

    private static JSONObject toolError(String text) throws JSONException {
        return new JSONObject()
                .put("content", new JSONArray().put(
                        new JSONObject().put("type", "text").put("text", text)))
                .put("isError", true);
    }

    /** Build an isError result; if even that fails (OOM), answer a fixed JSON. */
    private static LocalApi.HttpResponse safeToolError(Object id, String text) {
        try {
            return rpcResult(id, toolError(text));
        } catch (Throwable t) {
            return LocalApi.HttpResponse.json(200,
                    "{\"jsonrpc\":\"2.0\",\"id\":null,\"result\":{\"content\":"
                    + "[{\"type\":\"text\",\"text\":\"internal error\"}],"
                    + "\"isError\":true}}");
        }
    }

    private static LocalApi.HttpResponse jsonResponse(JSONObject o) throws JSONException {
        return LocalApi.HttpResponse.json(200, o.toString());
    }

    private static LocalApi.HttpResponse error(int status, String code, String message) {
        return LocalApi.HttpResponse.error(status, code, message);
    }

    private static String messageOf(Throwable t) {
        if (t == null) return "unknown error";
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    /**
     * Reject deep nesting before org.json's recursive parser can overflow the
     * stack. Braces and brackets inside strings are ignored.
     */
    static boolean depthOk(String json, int max) {
        if (json == null) return true;
        int depth = 0;
        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{' || c == '[') {
                depth++;
                if (depth > max) return false;
            } else if ((c == '}' || c == ']') && depth > 0) {
                depth--;
            }
        }
        return true;
    }

    private static String stripQuery(String path) {
        int q = path.indexOf('?');
        return q < 0 ? path : path.substring(0, q);
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> out = new HashMap<>();
        int q = raw.indexOf('?');
        if (q < 0) return out;
        String s = raw.substring(q + 1);
        if (s.isEmpty()) return out;
        for (String pair : s.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            try {
                key = URLDecoder.decode(key, "UTF-8");
                value = URLDecoder.decode(value, "UTF-8");
            } catch (Exception ignored) {
            }
            out.put(key, value);
        }
        return out;
    }

    /** Accept missing, application/json, application-slash-star or star-slash-star. */
    static boolean acceptOk(String accept) {
        if (accept == null || accept.trim().isEmpty()) return true;
        for (String part : accept.split(",")) {
            String media = part.trim();
            int semi = media.indexOf(';');
            if (semi >= 0) media = media.substring(0, semi).trim();
            media = media.toLowerCase(Locale.US);
            if (media.equals("application/json") || media.equals("application/*")
                    || media.equals("*/*")) {
                return true;
            }
        }
        return false;
    }

    /** Origin, when present, must be loopback on any port. */
    static boolean originAllowed(String origin) {
        String o = origin.trim();
        int scheme = o.indexOf("://");
        if (scheme >= 0) o = o.substring(scheme + 3);
        int slash = o.indexOf('/');
        if (slash >= 0) o = o.substring(0, slash);
        String host;
        if (o.startsWith("[")) {
            int close = o.indexOf(']');
            if (close < 0) return false;
            host = o.substring(0, close + 1);
            String after = o.substring(close + 1);
            if (!after.isEmpty() && !after.startsWith(":")) return false;
        } else {
            int colon = o.lastIndexOf(':');
            host = colon >= 0 ? o.substring(0, colon) : o;
        }
        return host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1")
                || host.equals("[::1]") || host.equals("::1");
    }

    // ---- tool definitions ---------------------------------------------------

    static JSONArray toolList() {
        try {
            JSONArray tools = new JSONArray();
            tools.put(tool("get_phone_status", "Phone status",
                    "Read the phone's model, Android and app version, battery percent, "
                    + "charging state, screen presence (busy/idle and since when), "
                    + "network type, whether the clip service is running, and whether "
                    + "all-files access is granted.",
                    schema(null, null)));
            tools.put(tool("list_files", "List files",
                    "List a directory under /storage/emulated/0. Android/data and "
                    + "Android/obb are hidden. Directories sort first, then by name.",
                    schema(obj(
                            "path", strProp("/sdcard"),
                            "limit", intProp(1, 2000, 500)), null)));
            tools.put(tool("get_file", "Read a file",
                    "Read a file under /storage/emulated/0. Small images (<= 4 MB) "
                    + "come back inline as image content, small UTF-8 text (<= 256 KB) "
                    + "as text content; anything else returns metadata plus a "
                    + "download_url that needs the same Authorization header.",
                    schema(obj("path", strProp(null)), arr("path"))));
            tools.put(tool("list_recent_photos", "List recent photos",
                    "List recent images from MediaStore, newest first. Files pushed "
                    + "from the Mac into Download/ZionConnect or Documents/ZionConnect "
                    + "are excluded.",
                    schema(obj(
                            "limit", intProp(1, 200, 50),
                            "since", minProp(0)), null)));
            tools.put(tool("get_photo", "Get a photo",
                    "Return a downscaled JPEG (long edge max_px, 256-2048) plus its "
                    + "EXIF date and size. Decoding uses inSampleSize, so a 50 MP "
                    + "photo is never decoded at full size.",
                    schema(obj(
                            "path", strProp(null),
                            "max_px", intProp(256, 2048, 1024)), arr("path"))));
            tools.put(tool("list_transcripts", "List transcripts",
                    "List the phone app's own transcription records, newest first.",
                    schema(obj("limit", intProp(1, 100, 20)), null)));
            tools.put(tool("get_transcript", "Get a transcript",
                    "Return one transcript's text, capped at 256 KB with a truncated flag.",
                    schema(obj("id", strProp(null)), arr("id"))));
            tools.put(tool("list_recent_notifications", "List recent notifications",
                    "List the last notifications the phone kept in memory, newest "
                    + "first. Returns an error unless the owner turned the notification "
                    + "feed on. Verification-code messages are never included; messaging "
                    + "apps carry only the app name and time (title and text omitted); "
                    + "other text is shortened and long digit runs are masked.",
                    schema(obj("limit", intProp(1, 50, 20)), null)));
            return tools;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JSONObject tool(String name, String title, String description,
                                   JSONObject inputSchema) throws JSONException {
        return new JSONObject()
                .put("name", name)
                .put("title", title)
                .put("description", description)
                .put("inputSchema", inputSchema)
                .put("annotations", new JSONObject()
                        .put("readOnlyHint", true)
                        .put("destructiveHint", false)
                        .put("idempotentHint", true)
                        .put("openWorldHint", false));
    }

    private static JSONObject schema(JSONObject properties, JSONArray required)
            throws JSONException {
        JSONObject s = new JSONObject();
        s.put("type", "object");
        if (properties != null) s.put("properties", properties);
        if (required != null) s.put("required", required);
        s.put("additionalProperties", false);
        return s;
    }

    private static JSONObject strProp(String def) throws JSONException {
        JSONObject p = new JSONObject().put("type", "string");
        if (def != null) p.put("default", def);
        return p;
    }

    private static JSONObject intProp(int min, int max, int def) throws JSONException {
        return new JSONObject().put("type", "integer")
                .put("minimum", min).put("maximum", max).put("default", def);
    }

    private static JSONObject minProp(int min) throws JSONException {
        return new JSONObject().put("type", "integer").put("minimum", min);
    }

    private static JSONObject obj(Object... kv) throws JSONException {
        JSONObject o = new JSONObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.put((String) kv[i], kv[i + 1]);
        }
        return o;
    }

    private static JSONArray arr(String... values) {
        JSONArray a = new JSONArray();
        for (String v : values) a.put(v);
        return a;
    }
}
