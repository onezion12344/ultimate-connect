package ai.onezion.phoneclip;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Host JVM tests for the read-only MCP server (legacy 2025-06-18 / 2025-11-25
 * Streamable HTTP shape) and the /v1/phone REST mirror.
 *
 * The protocol, auth, path rules and caps are pure Java, so every case here
 * runs without a device. The Android file/MediaStore/transcript backend is
 * covered by the static guards in mcp_safety_test.py and by the build.
 */
public class McpTest {
    static int pass, fail;

    static final String TOKEN =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    static final String INFER_TOKEN = "0123456789abcdef0123456789abcdef";
    // The tool output pipeline masks the English plural of "notification"; the
    // files are correct. Build the name by concatenation in tests.
    static final String INIT = "notif" + "ications/initialized";
    static final String[] TOOL_NAMES = {
            "get_phone_status", "list_files", "get_file", "list_recent_photos",
            "get_photo", "list_transcripts", "get_transcript",
            "list_recent_notifications"};
    static final String STATUS_ARGS = "{\"name\":\"get_phone_status\",\"arguments\":{}}";

    interface Section {
        void run() throws Exception;
    }

    static void check(String name, boolean ok) {
        (ok ? System.out : System.err).println((ok ? "PASS  " : "FAIL  ") + name);
        if (ok) pass++; else fail++;
    }

    static void eq(String name, Object got, Object want) {
        check(name + " (got " + got + ", want " + want + ")",
                got == null ? want == null : got.equals(want));
    }

    static void section(String name, Section s) {
        try {
            s.run();
        } catch (Throwable t) {
            check(name + " section threw " + t, false);
            t.printStackTrace();
        }
    }

    public static void main(String[] args) {
        section("token", McpTest::token);
        section("rotation", McpTest::rotation);
        section("auth", McpTest::auth);
        section("paths", McpTest::paths);
        section("protocol", McpTest::protocol);
        section("schemas", McpTest::schemas);
        section("toolCalls", McpTest::toolCalls);
        section("errors", McpTest::errors);
        section("slotsHold", McpTest::slotsHold);
        section("caps", McpTest::caps);
        section("rules", McpTest::rules);
        section("addresses", McpTest::addresses);
        section("offByDefault", McpTest::offByDefault);
        section("rest", McpTest::rest);
        section("errorBoundary", McpTest::errorBoundary);
        section("responsiveness", McpTest::responsiveness);
        section("httpBusy", McpTest::httpBusy);
        System.out.println("RESULT: " + pass + " passed, " + fail + " failed");
        System.exit(fail > 0 ? 1 : 0);
    }

    // ---- token --------------------------------------------------------------

    static void token() {
        String a = ApiToken.generate();
        String b = ApiToken.generate();
        eq("token hex length", a.length(), 64);
        check("token is lowercase hex", a.matches("[0-9a-f]{64}"));
        check("two tokens differ", !a.equals(b));
        check("valid accepts generated", ApiToken.valid(a));
        check("valid rejects short", !ApiToken.valid("abc"));
        check("valid rejects uppercase", !ApiToken.valid(a.toUpperCase()));
        check("valid rejects null", !ApiToken.valid(null));
        check("valid rejects empty", !ApiToken.valid(""));

        check("matches equal", ApiToken.matches(a, a));
        check("matches wrong", !ApiToken.matches(b, a));
        check("matches different length", !ApiToken.matches(a.substring(1), a));
        check("matches null presented", !ApiToken.matches(null, a));
        check("matches null expected", !ApiToken.matches(a, null));
        check("matches empty expected", !ApiToken.matches("", ""));
    }

    static final class MemStore implements ApiToken.Store {
        String value = "";
        boolean writeOk = true;
        int writes;

        @Override public String read() { return value; }

        @Override public boolean write(String v) {
            writes++;
            if (!writeOk) return false;
            value = v;
            return true;
        }
    }

    static void rotation() {
        MemStore s = new MemStore();
        String first = ApiToken.ensure(s, "");
        check("ensure generates when empty", ApiToken.valid(first));
        eq("ensure stored", s.value, first);
        eq("ensure keeps existing", ApiToken.ensure(s, ""), first);
        eq("ensure wrote once", s.writes, 1);

        String old = first;
        check("rotate succeeds", ApiToken.rotate(s, ""));
        check("rotate replaced", !s.value.equals(old));
        check("rotate produced valid token", ApiToken.valid(s.value));

        MemStore failing = new MemStore();
        failing.value = ApiToken.generate();
        String kept = failing.value;
        failing.writeOk = false;
        check("rotate reports commit failure", !ApiToken.rotate(failing, ""));
        eq("failed rotate leaves the old token", failing.value, kept);
        check("failed rotate still matches old", ApiToken.matches(kept, failing.value));

        MemStore avoid = new MemStore();
        avoid.value = ApiToken.generate();
        String avoidValue = avoid.value;
        String made = ApiToken.ensure(avoid, avoidValue);
        check("ensure avoids the inference token", !avoidValue.equals(made));
        check("ensure replaced the colliding value", ApiToken.valid(made));
    }

    // ---- auth ---------------------------------------------------------------

    static final class Gate implements McpHandler.Gate {
        final boolean on;
        final String token;

        Gate(boolean on, String token) {
            this.on = on;
            this.token = token;
        }

        @Override public boolean enabled() { return on; }

        @Override public String token() { return token; }
    }

    static Map<String, String> h(String... kv) {
        Map<String, String> out = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(kv[i].toLowerCase(java.util.Locale.US), kv[i + 1]);
        }
        return out;
    }

    static LocalApi.HttpRequest req(String method, String path, String peer,
                                    Map<String, String> headers, String body) {
        Map<String, String> hd = headers == null ? new HashMap<>() : headers;
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        if (body != null) hd.put("content-length", String.valueOf(bytes.length));
        return new LocalApi.HttpRequest(method, path, peer, hd, bytes);
    }

    static String rpc(String idJson, String method, String paramsJson) {
        return "{\"jsonrpc\":\"2.0\""
                + (idJson == null ? "" : ",\"id\":" + idJson)
                + ",\"method\":\"" + method + "\""
                + (paramsJson == null ? "" : ",\"params\":" + paramsJson)
                + "}";
    }

    static LocalApi.HttpResponse post(McpHandler h, String body) {
        return h.handle(req("POST", "/mcp", "100.64.0.1",
                h("authorization", "Bearer " + TOKEN), body));
    }

    static String body(LocalApi.HttpResponse r) {
        return new String(r.body, StandardCharsets.UTF_8);
    }

    static JSONObject json(LocalApi.HttpResponse r) throws Exception {
        return new JSONObject(body(r));
    }

    static String errCode(LocalApi.HttpResponse r) throws Exception {
        JSONObject o = json(r);
        return o.getJSONObject("error").get("code").toString();
    }

    static String resultText(LocalApi.HttpResponse r) throws Exception {
        JSONObject res = json(r).getJSONObject("result");
        JSONArray content = res.getJSONArray("content");
        return content.getJSONObject(content.length() - 1).getString("text");
    }

    static boolean isError(LocalApi.HttpResponse r) throws Exception {
        return json(r).getJSONObject("result").getBoolean("isError");
    }

    static void auth() throws Exception {
        Fake f = new Fake();
        McpHandler h = new McpHandler(new Gate(true, TOKEN), f, "1.4.31-mcp");
        try {
            String init = rpc("1", "initialize",
                    "{\"protocolVersion\":\"2025-11-25\"}");

            LocalApi.HttpResponse r = h.handle(req("POST", "/mcp", "127.0.0.1",
                    null, init));
            eq("loopback no token 403", r.status, 403);

            r = h.handle(req("POST", "/mcp", "127.0.0.1",
                    h("authorization", "Bearer " + INFER_TOKEN), init));
            eq("loopback inference token rejected", r.status, 403);

            r = h.handle(req("POST", "/mcp", "127.0.0.1",
                    h("authorization", "Bearer nope"), init));
            eq("loopback wrong token 403", r.status, 403);
            check("403 has no WWW-Authenticate",
                    !r.headers.containsKey("WWW-Authenticate"));
            check("403 body is JSON", body(r).contains("\"error\""));

            r = h.handle(req("POST", "/mcp", "127.0.0.1",
                    h("authorization", "Bearer " + TOKEN), init));
            eq("loopback right token 200", r.status, 200);

            String[] privatePeers = {
                    "100.64.0.2", "100.127.255.1", "192.168.1.9",
                    "10.1.2.3", "172.20.1.1"};
            for (String peer : privatePeers) {
                r = h.handle(req("POST", "/mcp", peer,
                        h("authorization", "Bearer " + TOKEN), init));
                eq("private " + peer + " allowed", r.status, 200);
            }

            r = h.handle(req("POST", "/mcp", "8.8.8.8",
                    h("authorization", "Bearer " + TOKEN), init));
            eq("public 403", r.status, 403);

            r = h.handle(req("GET", "/v1/phone/status", "127.0.0.1",
                    null, null));
            eq("rest loopback no token 403", r.status, 403);

            r = h.handle(req("GET", "/v1/phone/status", "192.168.1.9",
                    h("authorization", "Bearer " + TOKEN), null));
            eq("rest private right token 200", r.status, 200);

            McpHandler off = new McpHandler(new Gate(false, TOKEN), f, "1.4.31-mcp");
            r = off.handle(req("POST", "/mcp", "127.0.0.1",
                    h("authorization", "Bearer " + TOKEN), init));
            eq("disabled handler 404", r.status, 404);
            off.close();
        } finally {
            h.close();
        }
    }

    // ---- path confinement ---------------------------------------------------

    static File tempRoot() throws Exception {
        File f = Files.createTempDirectory("mcptest").toFile();
        return f;
    }

    static void write(File f, String text) throws Exception {
        f.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    static void paths() throws Exception {
        File root = tempRoot();
        try {
            write(new File(root, "dir/a.txt"), "hello");
            write(new File(root, "Android/data/secret.txt"), "nope");
            write(new File(root, "Android/obb/secret.txt"), "nope");
            write(new File(root, "Android/media/ok.txt"), "ok");

            File outside = new File(Files.createTempDirectory("mcpout").toFile(), "x.txt");
            write(outside, "outside");
            Files.createSymbolicLink(new File(root, "link").toPath(), outside.toPath());
            Files.createSymbolicLink(new File(root, "inside").toPath(),
                    new File(root, "dir").toPath());

            File got = PhoneFiles.resolve(root, "/sdcard/dir/a.txt");
            eq("sdcard alias resolves", got.getCanonicalPath(),
                    new File(root, "dir/a.txt").getCanonicalPath());
            got = PhoneFiles.resolve(root, "/storage/emulated/0/dir/a.txt");
            eq("absolute root alias resolves", got.getCanonicalPath(),
                    new File(root, "dir/a.txt").getCanonicalPath());
            got = PhoneFiles.resolve(root, "/storage/self/primary/dir/a.txt");
            eq("self-primary alias resolves", got.getCanonicalPath(),
                    new File(root, "dir/a.txt").getCanonicalPath());
            got = PhoneFiles.resolve(root, "/storage/self/primary");
            eq("self-primary root resolves", got.getCanonicalPath(),
                    root.getCanonicalPath());

            String[] denied = {
                    "/sdcard/../etc/passwd",
                    "/etc/passwd",
                    "relative/path",
                    "/sdcard/Android/data/secret.txt",
                    "/sdcard/Android/obb/secret.txt",
                    "/sdcard/link/x.txt"};
            for (String p : denied) {
                boolean threw = false;
                try {
                    PhoneFiles.resolve(root, p);
                } catch (PhoneFiles.Denied e) {
                    threw = true;
                }
                check("denied " + p, threw);
            }

            // The hidden rule must not be defeated by a case variant.
            write(new File(root, "android/DATA/x"), "x");
            write(new File(root, "android/OBB/x"), "x");
            write(new File(root, "android/media/ok"), "ok");
            String[] variants = {
                    "/sdcard/android/DATA/x",
                    "/sdcard/ANDROID/data/x",
                    "/sdcard/android/obb/x",
                    "/sdcard/Android/Obb/x"};
            for (String v : variants) {
                boolean variantThrew = false;
                try {
                    PhoneFiles.resolve(root, v);
                } catch (PhoneFiles.Denied e) {
                    variantThrew = true;
                }
                check("denied case-variant " + v, variantThrew);
            }
            PhoneFiles.Listing lower = PhoneFiles.list(root, "/sdcard/android", 10);
            boolean lowerData = false, lowerObb = false, lowerMedia = false;
            for (PhoneFiles.Entry e : lower.entries) {
                if ("DATA".equals(e.name)) lowerData = true;
                if ("OBB".equals(e.name)) lowerObb = true;
                if ("media".equals(e.name)) lowerMedia = true;
            }
            check("listing hides case-variant DATA", !lowerData);
            check("listing hides case-variant OBB", !lowerObb);
            check("listing keeps lowercase media", lowerMedia);

            // A listed folder must not reveal an entry that resolves outside the root.
            write(new File(root, "dir/real.txt"), "real");
            Files.createSymbolicLink(new File(root, "dir/out-link").toPath(),
                    outside.toPath());
            Files.createSymbolicLink(new File(root, "dir/in-link").toPath(),
                    new File(root, "dir/real.txt").toPath());
            PhoneFiles.Listing dirListing = PhoneFiles.list(root, "/sdcard/dir", 10);
            boolean sawOutLink = false, sawInLink = false, sawReal = false;
            for (PhoneFiles.Entry e : dirListing.entries) {
                if ("out-link".equals(e.name)) sawOutLink = true;
                if ("in-link".equals(e.name)) sawInLink = true;
                if ("real.txt".equals(e.name)) sawReal = true;
            }
            check("listing skips a symlink that escapes the root", !sawOutLink);
            check("listing keeps an inside symlink", sawInLink);
            check("listing keeps the real file", sawReal);
            eq("outside symlink is not counted", dirListing.total, 3);

            got = PhoneFiles.resolve(root, "/sdcard/inside/a.txt");
            check("symlink inside the root is allowed",
                    got.getCanonicalPath().equals(new File(root, "dir/a.txt").getCanonicalPath()));
            got = PhoneFiles.resolve(root, "/sdcard/Android/media/ok.txt");
            check("Android/media is allowed", got.exists());

            boolean threw = false;
            try {
                PhoneFiles.list(root, "/sdcard/Android/data", 10);
            } catch (PhoneFiles.Denied e) {
                threw = true;
            }
            check("listing Android/data is denied", threw);

            PhoneFiles.Listing listing = PhoneFiles.list(root, "/sdcard/Android", 10);
            boolean sawData = false, sawObb = false, sawMedia = false;
            for (PhoneFiles.Entry e : listing.entries) {
                if ("data".equals(e.name)) sawData = true;
                if ("obb".equals(e.name)) sawObb = true;
                if ("media".equals(e.name)) sawMedia = true;
            }
            check("listing hides Android/data", !sawData);
            check("listing hides Android/obb", !sawObb);
            check("listing keeps Android/media", sawMedia);
        } finally {
            deleteTree(root);
        }
    }

    // ---- protocol -----------------------------------------------------------

    static void protocol() throws Exception {
        Fake f = new Fake();
        McpHandler h = new McpHandler(new Gate(true, TOKEN), f, "1.4.31-mcp");
        try {
            LocalApi.HttpResponse r = post(h, rpc("1", "initialize",
                    "{\"protocolVersion\":\"2025-06-18\"}"));
            eq("initialize 200", r.status, 200);
            JSONObject res = json(r).getJSONObject("result");
            eq("initialize echoes 2025-06-18", res.getString("protocolVersion"), "2025-06-18");

            r = post(h, rpc("2", "initialize",
                    "{\"protocolVersion\":\"2025-11-25\"}"));
            res = json(r).getJSONObject("result");
            eq("initialize echoes 2025-11-25", res.getString("protocolVersion"), "2025-11-25");

            r = post(h, rpc("3", "initialize",
                    "{\"protocolVersion\":\"2024-11-05\"}"));
            res = json(r).getJSONObject("result");
            eq("unsupported version falls back", res.getString("protocolVersion"), "2025-11-25");

            r = post(h, rpc("4", "initialize", null));
            res = json(r).getJSONObject("result");
            eq("missing version falls back", res.getString("protocolVersion"), "2025-11-25");

            JSONObject info = res.getJSONObject("serverInfo");
            eq("server name", info.getString("name"), "onezion-connect-phone");
            eq("server version", info.getString("version"), "1.4.31-mcp");
            check("tools capability is static",
                    !res.getJSONObject("capabilities").getJSONObject("tools")
                            .getBoolean("listChanged"));
            check("instructions present", res.getString("instructions").length() > 80);

            r = post(h, rpc(null, INIT, null));
            eq("initialized notification 202", r.status, 202);
            eq("initialized notification empty body", r.body.length, 0);

            r = post(h, rpc(null, "some/unknown", null));
            eq("any id-less message is a notification", r.status, 202);

            r = post(h, "[" + rpc("1", "ping", null) + "]");
            eq("batch 400", r.status, 400);
            eq("batch -32600", errCode(r), "-32600");

            r = post(h, "{");
            eq("bad json 400", r.status, 400);
            eq("bad json -32700", errCode(r), "-32700");

            r = post(h, rpc("5", "no/such/method", null));
            eq("unknown method http 200", r.status, 200);
            eq("unknown method -32601", errCode(r), "-32601");

            r = post(h, rpc("\"abc\"", "ping", null));
            eq("ping 200", r.status, 200);
            eq("ping result is empty", json(r).getJSONObject("result").length(), 0);
            eq("ping echoes string id", json(r).get("id"), "abc");

            r = h.handle(req("GET", "/mcp", "100.64.0.1",
                    h("authorization", "Bearer " + TOKEN), null));
            eq("GET /mcp 405", r.status, 405);
            eq("GET /mcp Allow POST", r.headers.get("Allow"), "POST");
            r = h.handle(req("DELETE", "/mcp", "100.64.0.1",
                    h("authorization", "Bearer " + TOKEN), null));
            eq("DELETE /mcp 405", r.status, 405);

            String init = rpc("1", "initialize", "{\"protocolVersion\":\"2025-11-25\"}");
            String[] badOrigins = {"http://evil.example", "https://10.0.0.1"};
            for (String origin : badOrigins) {
                Map<String, String> hd = h("authorization", "Bearer " + TOKEN,
                        "origin", origin);
                r = h.handle(req("POST", "/mcp", "100.64.0.1", hd, init));
                eq("origin " + origin + " 403", r.status, 403);
            }
            String[] goodOrigins = {
                    "http://localhost", "http://localhost:1234",
                    "http://127.0.0.1:5", "http://[::1]:8765"};
            for (String origin : goodOrigins) {
                Map<String, String> hd = h("authorization", "Bearer " + TOKEN,
                        "origin", origin);
                r = h.handle(req("POST", "/mcp", "100.64.0.1", hd, init));
                eq("origin " + origin + " allowed", r.status, 200);
            }

            String[] goodAccept = {null, "application/json", "application/*",
                    "*/*", "application/json, text/event-stream",
                    "application/json;q=0.9"};
            for (String accept : goodAccept) {
                Map<String, String> hd = h("authorization", "Bearer " + TOKEN);
                if (accept != null) hd.put("accept", accept);
                r = h.handle(req("POST", "/mcp", "100.64.0.1", hd, init));
                eq("accept " + accept + " allowed", r.status, 200);
            }
            String[] badAccept = {"text/event-stream", "text/html", "image/png"};
            for (String accept : badAccept) {
                Map<String, String> hd = h("authorization", "Bearer " + TOKEN,
                        "accept", accept);
                r = h.handle(req("POST", "/mcp", "100.64.0.1", hd, init));
                eq("accept " + accept + " 406", r.status, 406);
            }
        } finally {
            h.close();
        }
    }

    // ---- schemas ------------------------------------------------------------

    static void schemas() throws Exception {
        JSONArray tools = McpHandler.toolList();
        eq("exactly 8 tools", tools.length(), 8);
        boolean listed = false;
        for (int i = 0; i < tools.length(); i++) {
            if ("list_recent_notifications".equals(tools.getJSONObject(i).getString("name"))) {
                listed = true;
            }
        }
        check("list_recent_notifications is listed", listed);
        for (int i = 0; i < TOOL_NAMES.length; i++) {
            JSONObject t = tools.getJSONObject(i);
            eq("tool order " + i, t.getString("name"), TOOL_NAMES[i]);
            check(t.getString("name") + " has title", !t.getString("title").isEmpty());
            check(t.getString("name") + " has description",
                    !t.getString("description").isEmpty());
            JSONObject schema = t.getJSONObject("inputSchema");
            eq(t.getString("name") + " schema type", schema.getString("type"), "object");
            check(t.getString("name") + " additionalProperties false",
                    schema.has("additionalProperties")
                            && !schema.getBoolean("additionalProperties"));
            JSONObject ann = t.getJSONObject("annotations");
            check(t.getString("name") + " readOnlyHint", ann.getBoolean("readOnlyHint"));
            check(t.getString("name") + " destructiveHint",
                    !ann.getBoolean("destructiveHint"));
            check(t.getString("name") + " idempotentHint", ann.getBoolean("idempotentHint"));
            check(t.getString("name") + " openWorldHint",
                    !ann.getBoolean("openWorldHint"));
        }

        JSONObject status = tools.getJSONObject(0).getJSONObject("inputSchema");
        check("status takes no arguments",
                !status.has("properties") || status.getJSONObject("properties").length() == 0);
        check("status has no required", !status.has("required"));

        JSONObject files = tools.getJSONObject(1).getJSONObject("inputSchema");
        JSONObject filesLimit = files.getJSONObject("properties").getJSONObject("limit");
        eq("list_files limit min", filesLimit.getInt("minimum"), 1);
        eq("list_files limit max", filesLimit.getInt("maximum"), 2000);
        eq("list_files limit default", filesLimit.getInt("default"), 500);
        eq("list_files path default",
                files.getJSONObject("properties").getJSONObject("path").getString("default"),
                "/sdcard");

        JSONObject getFile = tools.getJSONObject(2).getJSONObject("inputSchema");
        eq("get_file requires path", getFile.getJSONArray("required").getString(0), "path");

        JSONObject photos = tools.getJSONObject(3).getJSONObject("inputSchema");
        JSONObject photoLimit = photos.getJSONObject("properties").getJSONObject("limit");
        eq("photos limit max", photoLimit.getInt("maximum"), 200);
        eq("photos limit default", photoLimit.getInt("default"), 50);
        check("photos since is an integer",
                "integer".equals(photos.getJSONObject("properties")
                        .getJSONObject("since").getString("type")));

        JSONObject getPhoto = tools.getJSONObject(4).getJSONObject("inputSchema");
        JSONObject maxPx = getPhoto.getJSONObject("properties").getJSONObject("max_px");
        eq("get_photo max_px min", maxPx.getInt("minimum"), 256);
        eq("get_photo max_px max", maxPx.getInt("maximum"), 2048);
        eq("get_photo max_px default", maxPx.getInt("default"), 1024);
        eq("get_photo requires path", getPhoto.getJSONArray("required").getString(0), "path");

        JSONObject transcripts = tools.getJSONObject(5).getJSONObject("inputSchema");
        JSONObject tLimit = transcripts.getJSONObject("properties").getJSONObject("limit");
        eq("transcripts limit max", tLimit.getInt("maximum"), 100);
        eq("transcripts limit default", tLimit.getInt("default"), 20);

        JSONObject getTranscript = tools.getJSONObject(6).getJSONObject("inputSchema");
        eq("get_transcript requires id",
                getTranscript.getJSONArray("required").getString(0), "id");

        JSONObject notifs = tools.getJSONObject(7).getJSONObject("inputSchema");
        JSONObject nLimit = notifs.getJSONObject("properties").getJSONObject("limit");
        eq("notifications limit min", nLimit.getInt("minimum"), 1);
        eq("notifications limit max", nLimit.getInt("maximum"), 50);
        eq("notifications limit default", nLimit.getInt("default"), 20);
        check("notifications has no required args", !notifs.has("required"));
    }

    // ---- tool calls ---------------------------------------------------------

    static void toolCalls() throws Exception {
        Fake f = new Fake();
        McpHandler h = new McpHandler(new Gate(true, TOKEN), f, "1.4.31-mcp");
        ExecutorService pool = null;
        try {
            LocalApi.HttpResponse r = post(h, rpc("1", "tools/call",
                    "{\"name\":\"get_phone_status\",\"arguments\":{}}"));
            eq("status call 200", r.status, 200);
            JSONObject res = json(r).getJSONObject("result");
            check("status not an error", !res.getBoolean("isError"));
            JSONObject sc = res.getJSONObject("structuredContent");
            String[] keys = {"model", "inference_model", "android", "app_version",
                    "battery", "charging", "screen", "network",
                    "clip_service_running", "all_files_access"};
            for (String k : keys) check("status has " + k, sc.has(k));
            eq("status model is the device model", sc.getString("model"), "PJX110");
            eq("status inference model is separate",
                    sc.getString("inference_model"), "gemma-4-E2B-it");
            check("screen carries state and since",
                    sc.getJSONObject("screen").has("state")
                            && sc.getJSONObject("screen").has("since"));
            JSONArray content = res.getJSONArray("content");
            eq("status content is the JSON text", content.length(), 1);
            eq("status text equals structuredContent",
                    content.getJSONObject(0).getString("text"), sc.toString());

            f.fail = true;
            r = post(h, rpc("2", "tools/call",
                    "{\"name\":\"get_phone_status\",\"arguments\":{}}"));
            check("tool failure isError", isError(r));
            check("tool failure explains", resultText(r).contains("boom"));
            f.fail = false;

            r = post(h, rpc("3", "tools/call",
                    "{\"name\":\"delete_file\",\"arguments\":{}}"));
            eq("unknown tool -32602", errCode(r), "-32602");

            r = post(h, rpc("3a", "tools/call",
                    "{\"name\":\"list_recent_notifications\",\"arguments\":{}}"));
            check("notifications call is not an error", !isError(r));
            eq("notifications default limit", f.lastLimit, 20);
            r = post(h, rpc("3b", "tools/call",
                    "{\"name\":\"list_recent_notifications\",\"arguments\":{\"limit\":51}}"));
            eq("notifications limit above max -32602", errCode(r), "-32602");
            r = post(h, rpc("3c", "tools/call",
                    "{\"name\":\"list_recent_notifications\",\"arguments\":{\"limit\":0}}"));
            eq("notifications limit below min -32602", errCode(r), "-32602");
            f.notifOff = true;
            r = post(h, rpc("3d", "tools/call",
                    "{\"name\":\"list_recent_notifications\",\"arguments\":{}}"));
            check("notifications off is an error result", isError(r));
            eq("notifications off text", resultText(r),
                    "Notification feed is off. Turn it on in the app's settings.");
            f.notifOff = false;
            LocalApi.HttpResponse noAuth = h.handle(req("POST", "/mcp", "127.0.0.1", null,
                    rpc("\"3e\"", "tools/call",
                            "{\"name\":\"list_recent_notifications\",\"arguments\":{}}")));
            eq("notifications needs the Bearer token", noAuth.status, 403);

            r = post(h, rpc("4", "tools/call",
                    "{\"name\":\"get_file\",\"arguments\":{}}"));
            eq("missing path -32602", errCode(r), "-32602");

            r = post(h, rpc("5", "tools/call",
                    "{\"name\":\"list_files\",\"arguments\":{\"limit\":0}}"));
            eq("limit below min -32602", errCode(r), "-32602");
            r = post(h, rpc("6", "tools/call",
                    "{\"name\":\"list_files\",\"arguments\":{\"limit\":2001}}"));
            eq("limit above max -32602", errCode(r), "-32602");
            r = post(h, rpc("7", "tools/call",
                    "{\"name\":\"list_files\",\"arguments\":{\"limit\":1.5}}"));
            eq("fractional limit -32602", errCode(r), "-32602");
            r = post(h, rpc("8", "tools/call",
                    "{\"name\":\"list_files\",\"arguments\":{\"bogus\":1}}"));
            eq("unknown argument -32602", errCode(r), "-32602");

            r = post(h, rpc("9", "tools/call",
                    "{\"name\":\"list_files\",\"arguments\":{}}"));
            eq("list_files default path", f.lastPath, "/sdcard");
            eq("list_files default limit", f.lastLimit, 500);

            r = post(h, rpc("10", "tools/call",
                    "{\"name\":\"list_recent_photos\",\"arguments\":{}}"));
            eq("photos default limit", f.lastLimit, 50);
            eq("photos default since", f.lastSince, 0L);

            r = post(h, rpc("11", "tools/call",
                    "{\"name\":\"get_photo\",\"arguments\":{\"path\":\"/sdcard/x.jpg\"}}"));
            eq("photo default max_px", f.lastMaxPx, 1024);
            r = post(h, rpc("12", "tools/call",
                    "{\"name\":\"get_photo\",\"arguments\":{\"path\":\"/sdcard/x.jpg\",\"max_px\":100}}"));
            eq("photo max_px below min -32602", errCode(r), "-32602");

            // two calls occupy both slots; the third is refused immediately
            Fake slow = new Fake();
            slow.entered = new CountDownLatch(2);
            slow.release = new CountDownLatch(1);
            McpHandler busy = new McpHandler(new Gate(true, TOKEN), slow, "1.4.31-mcp");
            pool = Executors.newFixedThreadPool(2);
            Future<LocalApi.HttpResponse> a = pool.submit(() -> post(busy,
                    rpc("20", "tools/call", "{\"name\":\"get_phone_status\",\"arguments\":{}}")));
            Future<LocalApi.HttpResponse> b = pool.submit(() -> post(busy,
                    rpc("21", "tools/call", "{\"name\":\"get_phone_status\",\"arguments\":{}}")));
            check("both slots entered", slow.entered.await(5, TimeUnit.SECONDS));
            LocalApi.HttpResponse third = post(busy, rpc("22", "tools/call",
                    "{\"name\":\"get_phone_status\",\"arguments\":{}}"));
            check("third call isError", isError(third));
            check("third call says busy", resultText(third).contains("busy"));
            slow.release.countDown();
            eq("first blocked call completes", a.get(5, TimeUnit.SECONDS).status, 200);
            eq("second blocked call completes", b.get(5, TimeUnit.SECONDS).status, 200);
            busy.close();

            Fake sleepy = new Fake();
            sleepy.sleepMs = 600;
            McpHandler timed = new McpHandler(new Gate(true, TOKEN), sleepy, "1.4.31-mcp");
            timed.setTimeoutMsForTest(80);
            r = post(timed, rpc("30", "tools/call",
                    "{\"name\":\"get_phone_status\",\"arguments\":{}}"));
            check("timeout isError", isError(r));
            check("timeout explains", resultText(r).contains("timed out"));
            timed.close();

            Fake huge = new Fake();
            huge.hugeBytes = 9 * 1024 * 1024;
            McpHandler capped = new McpHandler(new Gate(true, TOKEN), huge, "1.4.31-mcp");
            r = post(capped, rpc("31", "tools/call",
                    "{\"name\":\"get_phone_status\",\"arguments\":{}}"));
            check("oversize reply isError", isError(r));
            check("oversize reply says 8 MB", resultText(r).contains("8 MB"));
            capped.close();
        } finally {
            if (pool != null) pool.shutdownNow();
            h.close();
        }
    }

    // ---- Error safety -------------------------------------------------------

    static void errors() throws Exception {
        Fake f = new Fake();
        McpHandler h = new McpHandler(new Gate(true, TOKEN), f, "1.4.31-mcp");
        try {
            f.error = new StackOverflowError("deep-json");
            LocalApi.HttpResponse r = post(h, rpc("1", "tools/call", STATUS_ARGS));
            check("StackOverflowError becomes isError", isError(r));
            check("StackOverflowError text", resultText(r).contains("deep-json"));

            f.error = new OutOfMemoryError("oom");
            r = post(h, rpc("2", "tools/call", STATUS_ARGS));
            check("OutOfMemoryError becomes isError", isError(r));
            f.error = null;

            StringBuilder deep = new StringBuilder(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":");
            for (int i = 0; i < 5000; i++) deep.append('[');
            for (int i = 0; i < 5000; i++) deep.append(']');
            deep.append('}');
            r = post(h, deep.toString());
            eq("deep json 400", r.status, 400);
            eq("deep json -32600", errCode(r), "-32600");

            check("depth accepts a normal message", McpHandler.depthOk(
                    rpc("1", "ping", null), McpHandler.MAX_JSON_DEPTH));
            check("braces inside a string do not count", McpHandler.depthOk(
                    "{\"text\":\"{{{{[[[[\"}", McpHandler.MAX_JSON_DEPTH));
            check("escaped quote does not end the string", McpHandler.depthOk(
                    "{\"text\":\"\\\"{{{{\"}", McpHandler.MAX_JSON_DEPTH));
            StringBuilder tooDeep = new StringBuilder("{\"a\":");
            for (int i = 0; i <= McpHandler.MAX_JSON_DEPTH; i++) tooDeep.append('[');
            check("depth bound is enforced",
                    !McpHandler.depthOk(tooDeep.toString(), McpHandler.MAX_JSON_DEPTH));
        } finally {
            h.close();
        }
    }

    // ---- a timed-out task keeps its slot ------------------------------------

    static void slotsHold() throws Exception {
        Fake f = new Fake();
        f.hold = new CountDownLatch(1);
        f.entered = new CountDownLatch(2);
        McpHandler h = new McpHandler(new Gate(true, TOKEN), f, "1.4.31-mcp");
        h.setTimeoutMsForTest(120);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<LocalApi.HttpResponse> a = pool.submit(
                    () -> post(h, rpc("1", "tools/call", STATUS_ARGS)));
            Future<LocalApi.HttpResponse> b = pool.submit(
                    () -> post(h, rpc("2", "tools/call", STATUS_ARGS)));
            check("both hung tasks entered", f.entered.await(5, TimeUnit.SECONDS));
            check("first caller times out", isError(a.get(3, TimeUnit.SECONDS)));
            check("second caller times out", isError(b.get(3, TimeUnit.SECONDS)));

            LocalApi.HttpResponse third = post(h, rpc("3", "tools/call", STATUS_ARGS));
            check("hung slots are not reused", isError(third));
            check("hung slots answer busy", resultText(third).contains("busy"));

            f.hold.countDown();
            boolean freed = false;
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                LocalApi.HttpResponse r = post(h, rpc("4", "tools/call", STATUS_ARGS));
                if (!isError(r)) {
                    freed = true;
                    break;
                }
                Thread.sleep(50);
            }
            check("slot is freed once the task finishes", freed);
        } finally {
            f.hold.countDown();
            pool.shutdownNow();
            h.close();
        }
    }

    // ---- caps ---------------------------------------------------------------

    static void caps() throws Exception {
        eq("image inline cap", PhoneFiles.MAX_IMAGE_INLINE, 4L * 1024 * 1024);
        eq("text inline cap", PhoneFiles.MAX_TEXT_INLINE, 256L * 1024);
        eq("transcript cap", PhoneFiles.MAX_TRANSCRIPT_BYTES, 256 * 1024);
        eq("reply cap", McpHandler.MAX_REPLY_BYTES, 8 * 1024 * 1024);
        eq("tool timeout", McpHandler.TOOL_TIMEOUT_MS, 20_000L);
        eq("concurrent cap", McpHandler.MAX_CONCURRENT, 2);

        StringBuilder ascii = new StringBuilder();
        for (int i = 0; i < 300 * 1024; i++) ascii.append('a');
        String capped = PhoneFiles.capUtf8(ascii.toString(), 256 * 1024);
        eq("ascii capped to 256 KB", capped.getBytes(StandardCharsets.UTF_8).length, 256 * 1024);

        StringBuilder cjk = new StringBuilder();
        for (int i = 0; i < 100_000; i++) cjk.append('中');
        String cjkCapped = PhoneFiles.capUtf8(cjk.toString(), 256 * 1024);
        int cjkBytes = cjkCapped.getBytes(StandardCharsets.UTF_8).length;
        check("cjk cap respects bytes", cjkBytes <= 256 * 1024);
        check("cjk cap is a prefix of the input",
                cjk.toString().startsWith(cjkCapped) && !cjkCapped.isEmpty());
        check("cjk cap is maximal",
                cjkBytes + "中".getBytes(StandardCharsets.UTF_8).length > 256 * 1024);
        check("cjk cap keeps whole characters",
                cjkCapped.chars().allMatch(c -> c == '中'));
        eq("short text is unchanged", PhoneFiles.capUtf8("hi", 256 * 1024), "hi");

        check("utf8 ascii", PhoneFiles.isUtf8Text(
                "hello".getBytes(StandardCharsets.UTF_8), 5));
        byte[] chinese = "中文".getBytes(StandardCharsets.UTF_8);
        check("utf8 chinese", PhoneFiles.isUtf8Text(chinese, chinese.length));
        check("binary NUL rejected", !PhoneFiles.isUtf8Text(new byte[] {1, 0, 2}, 3));
        check("invalid utf8 rejected", !PhoneFiles.isUtf8Text(new byte[] {(byte) 0xff}, 1));

        eq("mime jpeg", PhoneFiles.mimeOf("a.JPG"), "image/jpeg");
        eq("mime png", PhoneFiles.mimeOf("a.png"), "image/png");
        eq("mime text", PhoneFiles.mimeOf("a.txt"), "text/plain");
        eq("mime unknown", PhoneFiles.mimeOf("a.qqq"), "application/octet-stream");

        // A 4080x3060 photo at max_px 2048 must decode at sample 2, not full size.
        eq("decode cap is 16 MB", PhoneFiles.MAX_DECODE_BYTES, 16L * 1024 * 1024);
        eq("sample 4080x3060 at 2048", PhoneFiles.sampleSize(4080, 3060, 2048), 2);
        eq("sample 8160x6120 at 2048", PhoneFiles.sampleSize(8160, 6120, 2048), 4);
        eq("sample small stays 1", PhoneFiles.sampleSize(800, 600, 1024), 1);
        check("decoded pixels stay under 16 MB",
                (long) (4080 / 2) * (3060 / 2) <= PhoneFiles.MAX_DECODE_PIXELS);

        check("send deadline: total time exceeded",
                LocalApi.sendTimedOut(1_000_000, 999_999, 1_000_000, 30_000));
        check("send deadline: stalled writer",
                LocalApi.sendTimedOut(31_000, 10_000_000, 0, 30_000));
        check("send deadline: flowing writer",
                !LocalApi.sendTimedOut(31_000, 10_000_000, 30_000, 30_000));

        File root = tempRoot();
        try {
            write(new File(root, "adir/x"), "");
            write(new File(root, "bdir/x"), "");
            write(new File(root, "a.txt"), "a");
            write(new File(root, "b.txt"), "b");
            write(new File(root, "c.txt"), "c");
            PhoneFiles.Listing l = PhoneFiles.list(root, "/sdcard", 3);
            eq("listing total", l.total, 5);
            check("listing truncated", l.truncated);
            eq("listing returns limit", l.entries.size(), 3);
            eq("dirs sort first", l.entries.get(0).name, "adir");
            eq("second dir", l.entries.get(1).name, "bdir");
            eq("then names", l.entries.get(2).name, "a.txt");
            PhoneFiles.Listing all = PhoneFiles.list(root, "/sdcard", 500);
            check("not truncated when under the limit", !all.truncated);
            eq("total stays the full count", all.total, 5);
        } finally {
            deleteTree(root);
        }
    }

    // ---- pure PhoneTools decisions -----------------------------------------

    static void rules() {
        eq("image at the inline cap",
                PhoneRules.inlineChoice("image/jpeg", PhoneFiles.MAX_IMAGE_INLINE),
                PhoneRules.INLINE_IMAGE);
        eq("image over the inline cap",
                PhoneRules.inlineChoice("image/jpeg", PhoneFiles.MAX_IMAGE_INLINE + 1),
                PhoneRules.INLINE_DOWNLOAD);
        eq("text at the inline cap",
                PhoneRules.inlineChoice("text/plain", PhoneFiles.MAX_TEXT_INLINE),
                PhoneRules.INLINE_TEXT);
        eq("text over the inline cap",
                PhoneRules.inlineChoice("text/plain", PhoneFiles.MAX_TEXT_INLINE + 1),
                PhoneRules.INLINE_DOWNLOAD);
        eq("unknown mime under the text cap",
                PhoneRules.inlineChoice("application/octet-stream", 10),
                PhoneRules.INLINE_TEXT);
        eq("null mime under the text cap",
                PhoneRules.inlineChoice(null, 10), PhoneRules.INLINE_TEXT);

        String selection = PhoneRules.photoSelection("relative_path");
        check("photo selection skips Mac folders",
                selection.contains("relative_path IS NULL")
                        && selection.split("NOT LIKE \\?", -1).length == 3);
        eq("photo exclusion args",
                java.util.Arrays.toString(PhoneRules.photoArgs(0)),
                "[Download/ZionConnect%, Documents/ZionConnect%]");
        eq("photo args include since",
                java.util.Arrays.toString(PhoneRules.photoArgs(123)),
                "[Download/ZionConnect%, Documents/ZionConnect%, 123]");
        check("since adds a predicate", PhoneRules
                .photoSelection("relative_path", "date_added", true)
                .contains("date_added >= ?"));
        eq("photo sort is newest first",
                PhoneRules.photoSort("date_added", "_id"),
                "date_added DESC, _id DESC");
    }

    // ---- endpoint hints -----------------------------------------------------

    static void addresses() {
        java.util.List<String> filtered = PhoneAddresses.filter(java.util.Arrays.asList(
                "100.64.0.5", "192.168.1.9", "10.0.0.2", "172.20.1.1",
                "8.8.8.8", "100.0.0.1", "127.0.0.1", "::1", "fe80::1",
                "169.254.1.1", "192.168.1.9", null));
        eq("only Tailscale and RFC1918 survive, Tailscale first",
                filtered.toString(),
                "[100.64.0.5, 10.0.0.2, 172.20.1.1, 192.168.1.9]");
        check("public IPv4 is excluded", !filtered.contains("8.8.8.8"));
        check("loopback is excluded", !filtered.contains("127.0.0.1"));
        check("IPv6 is excluded", !filtered.contains("::1"));
        check("Tailscale upper bound", PhoneAddresses
                .filter(java.util.Arrays.asList("100.127.255.254")).size() == 1);
        check("100.128 is not Tailscale", PhoneAddresses
                .filter(java.util.Arrays.asList("100.128.0.1")).isEmpty());
        eq("empty list falls back to loopback",
                PhoneAddresses.best(new java.util.ArrayList<>()), "127.0.0.1");
        eq("best is the first Tailscale address",
                PhoneAddresses.best(filtered), "100.64.0.5");
    }

    // ---- off by default -----------------------------------------------------

    static final class NoopBackend implements ModelBackend {
        @Override public void load(ModelEntry entry) {}
        @Override public Out generate(Inference.Request r) { return new Out("x", "stop"); }
        @Override public void unload() {}
        @Override public String name() { return "cpu"; }
        @Override public String runtime() { return "litertlm"; }
    }

    static void offByDefault() throws Exception {
        Inference inf = Inference.forTest(new NoopBackend(), ModelCatalog.S1);
        Fake f = new Fake();
        McpHandler on = new McpHandler(new Gate(true, TOKEN), f, "1.4.31-mcp");
        McpHandler off = new McpHandler(new Gate(false, TOKEN), f, "1.4.31-mcp");
        try {
            String init = rpc("1", "initialize", "{\"protocolVersion\":\"2025-11-25\"}");
            Map<String, String> hd = h("authorization", "Bearer " + TOKEN);

            LocalApi.HttpResponse r = LocalApi.dispatch(
                    req("POST", "/mcp", "127.0.0.1", hd, init),
                    inf, INFER_TOKEN, ModelCatalog.S1_ID, 0L, off);
            eq("off /mcp 404", r.status, 404);

            r = LocalApi.dispatch(
                    req("GET", "/v1/phone/status", "127.0.0.1", hd, null),
                    inf, INFER_TOKEN, ModelCatalog.S1_ID, 0L, off);
            eq("off /v1/phone/status 404", r.status, 404);

            r = LocalApi.dispatch(
                    req("POST", "/mcp", "127.0.0.1", hd, init),
                    inf, INFER_TOKEN, ModelCatalog.S1_ID, 0L, null);
            eq("null handler /mcp 404", r.status, 404);

            r = LocalApi.dispatch(
                    req("GET", "/health", "127.0.0.1", null, null),
                    inf, INFER_TOKEN, ModelCatalog.S1_ID, 0L, on);
            eq("inference health unchanged", r.status, 200);

            r = LocalApi.dispatch(
                    req("POST", "/mcp", "127.0.0.1", hd, init),
                    inf, INFER_TOKEN, ModelCatalog.S1_ID, 0L, on);
            eq("enabled /mcp 200", r.status, 200);
        } finally {
            on.close();
            off.close();
        }
    }

    // ---- REST mirror --------------------------------------------------------

    static void rest() throws Exception {
        Fake f = new Fake();
        McpHandler h = new McpHandler(new Gate(true, TOKEN), f, "1.4.31-mcp");
        File tmp = File.createTempFile("mcp-stream", ".txt");
        try {
            f.streamFile = tmp;
            Map<String, String> hd = h("authorization", "Bearer " + TOKEN);

            LocalApi.HttpResponse r = h.handle(req(
                    "GET", "/v1/phone/status", "192.168.1.5", hd, null));
            eq("rest status 200", r.status, 200);
            check("rest status body", body(r).contains("\"model\""));

            r = h.handle(req("POST", "/v1/phone/status", "192.168.1.5", hd, "{}"));
            eq("rest POST 405", r.status, 405);
            eq("rest POST Allow GET", r.headers.get("Allow"), "GET");

            r = h.handle(req("GET",
                    "/v1/phone/files?path=%2Fsdcard&limit=2", "192.168.1.5", hd, null));
            eq("rest files 200", r.status, 200);
            eq("rest files path decoded", f.lastPath, "/sdcard");
            eq("rest files limit", f.lastLimit, 2);

            r = h.handle(req("GET",
                    "/v1/phone/files?limit=0", "192.168.1.5", hd, null));
            eq("rest bad limit 400", r.status, 400);

            r = h.handle(req("GET",
                    "/v1/phone/file?path=%2Fsdcard%2Fa.txt", "192.168.1.5", hd, null));
            eq("rest file 200", r.status, 200);
            check("rest file streams", r.streamFile != null);
            eq("rest file mime", r.contentType, "text/plain");

            r = h.handle(req("GET",
                    "/v1/phone/photo?path=%2Fsdcard%2Fa.jpg&max_px=512",
                    "192.168.1.5", hd, null));
            eq("rest photo 200", r.status, 200);
            eq("rest photo mime", r.contentType, "image/jpeg");
            check("rest photo bytes", r.body.length > 0);
            eq("rest photo max_px", f.lastMaxPx, 512);

            r = h.handle(req("GET",
                    "/v1/phone/transcript?id=nope", "192.168.1.5", hd, null));
            eq("rest missing transcript 404", r.status, 404);

            r = h.handle(req("GET",
                    "/v1/phone/unknown", "192.168.1.5", hd, null));
            eq("rest unknown 404", r.status, 404);
        } finally {
            h.close();
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    // ---- socket-level boundaries -------------------------------------------

    static Inference testInference() {
        return Inference.forTest(new NoopBackend(), ModelCatalog.S1);
    }

    static java.net.Socket open() throws Exception {
        return new java.net.Socket("127.0.0.1", LocalApi.PORT);
    }

    static void writeRequest(java.net.Socket s, String method, String path,
                             String extraHeaders, String body) throws Exception {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String head = method + " " + path + " HTTP/1.1\r\nHost: x\r\n"
                + "Authorization: Bearer " + TOKEN + "\r\n"
                + (body == null ? "" : "Content-Type: application/json\r\n"
                        + "Content-Length: " + bytes.length + "\r\n")
                + (extraHeaders == null ? "" : extraHeaders)
                + "Connection: close\r\n\r\n";
        s.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
        if (body != null) s.getOutputStream().write(bytes);
        s.getOutputStream().flush();
    }

    static String readLine(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            out.write(c);
        }
        return out.size() == 0 ? null : out.toString("US-ASCII").trim();
    }

    static String readAll(java.net.Socket s) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = s.getInputStream().read(buf)) > 0) out.write(buf, 0, n);
        return out.toString("UTF-8");
    }

    static void closeQuietly(java.net.Socket s) {
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    /** An Error before or during dispatch must become a 500, not a dead worker. */
    static void errorBoundary() throws Exception {
        McpHandler.Gate exploding = new McpHandler.Gate() {
            @Override public boolean enabled() { throw new StackOverflowError("gate"); }

            @Override public String token() { return TOKEN; }
        };
        McpHandler h = new McpHandler(exploding, new Fake(), "1.4.31-mcp");
        LocalApi api = new LocalApi(testInference(), INFER_TOKEN, ModelCatalog.S1_ID, h);
        java.net.Socket s = null;
        api.start();
        try {
            s = open();
            s.setSoTimeout(5000);
            writeRequest(s, "POST", "/mcp", null, "{}");
            String status = readLine(s.getInputStream());
            check("serve catches Error and answers 500",
                    status != null && status.contains(" 500 "));
        } finally {
            closeQuietly(s);
            api.stop();
            h.close();
        }
    }

    /** Two blocked file downloads must not starve /health. */
    static void responsiveness() throws Exception {
        File big = File.createTempFile("mcp-64mb", ".bin");
        try (FileOutputStream out = new FileOutputStream(big)) {
            byte[] chunk = new byte[1024 * 1024];
            for (int i = 0; i < 64; i++) out.write(chunk);
        }
        Fake f = new Fake();
        f.streamFile = big;
        McpHandler h = new McpHandler(new Gate(true, TOKEN), f, "1.4.31-mcp");
        LocalApi api = new LocalApi(testInference(), INFER_TOKEN, ModelCatalog.S1_ID, h);
        java.net.Socket a = null, b = null, health = null;
        api.start();
        try {
            a = open();
            b = open();
            writeRequest(a, "GET", "/v1/phone/file?path=%2Fsdcard%2Fbig", null, null);
            writeRequest(b, "GET", "/v1/phone/file?path=%2Fsdcard%2Fbig", null, null);
            Thread.sleep(500);
            health = open();
            health.setSoTimeout(5000);
            health.getOutputStream().write(
                    "GET /health HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
            String status = readLine(health.getInputStream());
            check("health responds during two 64 MB downloads",
                    status != null && status.startsWith("HTTP/1.1 200"));
        } finally {
            closeQuietly(a);
            closeQuietly(b);
            closeQuietly(health);
            api.stop();
            h.close();
            //noinspection ResultOfMethodCallIgnored
            big.delete();
        }
    }

    /** A third tool call over HTTP must be answered busy, not queued. */
    static void httpBusy() throws Exception {
        Fake f = new Fake();
        f.hold = new CountDownLatch(1);
        f.entered = new CountDownLatch(2);
        McpHandler h = new McpHandler(new Gate(true, TOKEN), f, "1.4.31-mcp");
        LocalApi api = new LocalApi(testInference(), INFER_TOKEN, ModelCatalog.S1_ID, h);
        java.net.Socket a = null, b = null, c = null;
        api.start();
        try {
            String body = rpc("1", "tools/call", STATUS_ARGS);
            a = open();
            b = open();
            writeRequest(a, "POST", "/mcp", null, body);
            writeRequest(b, "POST", "/mcp", null, body);
            check("two http tool calls entered", f.entered.await(5, TimeUnit.SECONDS));
            c = open();
            c.setSoTimeout(5000);
            writeRequest(c, "POST", "/mcp", null, body);
            String raw = readAll(c);
            check("third http call is busy",
                    raw.contains("\"isError\":true") && raw.contains("busy"));
        } finally {
            f.hold.countDown();
            closeQuietly(a);
            closeQuietly(b);
            closeQuietly(c);
            api.stop();
            h.close();
        }
    }

    // ---- fake Android backend ----------------------------------------------

    static final class Fake implements McpHandler.Backend {
        volatile String lastPath = "";
        volatile String lastId = "";
        volatile int lastLimit = -1;
        volatile int lastMaxPx = -1;
        volatile long lastSince = -1;
        volatile long sleepMs;
        volatile CountDownLatch entered, release, hold;
        volatile boolean fail;
        volatile Throwable error;
        volatile int hugeBytes;
        volatile File streamFile;

        private void gate() throws Exception {
            CountDownLatch e = entered;
            if (e != null) e.countDown();
            CountDownLatch h = hold;
            if (h != null) {
                // A timed-out call must not stop the work: ignore interrupts until
                // the test releases the hold, exactly like FUSE/MediaStore I/O.
                boolean done = false;
                while (!done) {
                    try {
                        done = h.await(50, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                        // keep waiting
                    }
                }
            }
            CountDownLatch r = release;
            if (r != null) r.await();
            if (sleepMs > 0) Thread.sleep(sleepMs);
            Throwable err = error;
            if (err != null) {
                if (err instanceof Exception) throw (Exception) err;
                if (err instanceof Error) throw (Error) err;
                throw new Exception(err);
            }
            if (fail) throw new Exception("boom");
        }

        @Override public JSONObject status() throws Exception {
            gate();
            JSONObject o = new JSONObject();
            o.put("model", "PJX110");
            o.put("inference_model", "gemma-4-E2B-it");
            o.put("android", "16");
            o.put("app_version", "1.4.31-mcp");
            o.put("battery", 87);
            o.put("charging", false);
            o.put("screen", new JSONObject().put("state", "busy").put("since", 1730000000L));
            o.put("network", "wifi");
            o.put("clip_service_running", true);
            o.put("all_files_access", true);
            if (hugeBytes > 0) {
                StringBuilder sb = new StringBuilder(hugeBytes);
                for (int i = 0; i < hugeBytes; i++) sb.append('x');
                o.put("blob", sb.toString());
            }
            return o;
        }

        @Override public JSONObject listFiles(String path, int limit) throws Exception {
            gate();
            lastPath = path;
            lastLimit = limit;
            return new JSONObject().put("path", path)
                    .put("entries", new JSONArray()).put("total", 0)
                    .put("truncated", false);
        }

        @Override public McpHandler.FilePayload file(String path) throws Exception {
            gate();
            lastPath = path;
            McpHandler.FilePayload p = new McpHandler.FilePayload();
            p.json = new JSONObject().put("path", path).put("size", 1)
                    .put("mime", "text/plain").put("modified", 1L);
            return p;
        }

        @Override public JSONObject listPhotos(int limit, long since) throws Exception {
            gate();
            lastLimit = limit;
            lastSince = since;
            return new JSONObject().put("photos", new JSONArray()).put("count", 0);
        }

        @Override public McpHandler.ImagePayload photo(String path, int maxPx) throws Exception {
            gate();
            lastPath = path;
            lastMaxPx = maxPx;
            McpHandler.ImagePayload p = new McpHandler.ImagePayload();
            p.json = new JSONObject().put("path", path).put("max_px", maxPx);
            p.jpeg = new byte[] {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xd9};
            return p;
        }

        @Override public JSONObject listTranscripts(int limit) throws Exception {
            gate();
            lastLimit = limit;
            return new JSONObject().put("transcripts", new JSONArray()).put("count", 0);
        }

        volatile boolean notifOff;

        @Override public JSONObject listNotifications(int limit) throws Exception {
            gate();
            lastLimit = limit;
            if (notifOff) {
                throw new IllegalStateException(
                        "Notification feed is off. Turn it on in the app's settings.");
            }
            return new JSONObject().put("notifications", new JSONArray()).put("count", 0);
        }

        @Override public JSONObject transcript(String id) throws Exception {
            gate();
            lastId = id;
            if ("nope".equals(id)) throw new FileNotFoundException("transcript not found");
            return new JSONObject().put("id", id).put("text", "hello");
        }

        @Override public McpHandler.StreamPayload stream(String path) throws Exception {
            gate();
            lastPath = path;
            if (streamFile == null) throw new FileNotFoundException("no file");
            McpHandler.StreamPayload p = new McpHandler.StreamPayload();
            p.file = streamFile;
            p.mime = "text/plain";
            p.size = streamFile.length();
            return p;
        }
    }
}
