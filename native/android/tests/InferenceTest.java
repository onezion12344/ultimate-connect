package ai.onezion.phoneclip;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

public class InferenceTest {
    static int pass, fail;

    static void check(String name, boolean ok) {
        (ok ? System.out : System.err).println((ok ? "PASS  " : "FAIL  ") + name);
        if (ok) pass++; else fail++;
    }

    static void eq(String name, Object got, Object want) {
        check(name + " (got " + got + ", want " + want + ")",
                got == null ? want == null : got.equals(want));
    }

    public static void main(String[] args) throws Exception {
        catalog();
        netPolicy();
        protocol();
        modelStore();
        inferenceState();
        localApi();
        System.out.println("RESULT: " + pass + " passed, " + fail + " failed");
        // Explicit exit: a leaked non-daemon thread must not hang the run after the
        // verdict is printed.
        System.exit(fail > 0 ? 1 : 0);
    }

    static void catalog() {
        ModelEntry e = ModelCatalog.S1;
        eq("catalog size", ModelCatalog.ALL.size(), 1);
        eq("catalog id", e.id, "gemma-4-E2B-it");
        eq("catalog file", e.fileName, "gemma-4-E2B-it.litertlm");
        eq("catalog size bytes", e.sizeBytes, 2588147712L);
        eq("catalog sha256", e.sha256,
                "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c");
        check("url https", e.downloadUrl.startsWith("https://"));
        check("url ends with file", e.downloadUrl.endsWith("/" + e.fileName));
        eq("license", e.license, "Apache-2.0");
        eq("runtime", e.runtime, "litertlm");
        eq("size label", e.sizeLabel(), "2.6 GB");
        check("byId found", ModelCatalog.byId("gemma-4-E2B-it") == e);
        check("byId missing", ModelCatalog.byId("nope") == null);
    }

    static void netPolicy() {
        eq("loopback v4", NetPolicy.classify("127.0.0.1"), NetPolicy.Source.LOOPBACK);
        eq("loopback v6", NetPolicy.classify("::1"), NetPolicy.Source.LOOPBACK);
        eq("loopback mapped", NetPolicy.classify("::ffff:127.0.0.1"), NetPolicy.Source.LOOPBACK);
        eq("tailscale low", NetPolicy.classify("100.64.0.10"), NetPolicy.Source.PRIVATE);
        eq("tailscale high", NetPolicy.classify("100.64.0.10"), NetPolicy.Source.PRIVATE);
        eq("tailscale below", NetPolicy.classify("100.63.255.254"), NetPolicy.Source.PUBLIC);
        eq("tailscale above", NetPolicy.classify("100.128.0.1"), NetPolicy.Source.PUBLIC);
        eq("rfc1918 10", NetPolicy.classify("10.0.0.5"), NetPolicy.Source.PRIVATE);
        eq("rfc1918 172", NetPolicy.classify("172.16.0.1"), NetPolicy.Source.PRIVATE);
        eq("rfc1918 172 edge", NetPolicy.classify("172.31.255.254"), NetPolicy.Source.PRIVATE);
        eq("rfc1918 172 out", NetPolicy.classify("172.32.0.1"), NetPolicy.Source.PUBLIC);
        eq("rfc1918 192", NetPolicy.classify("192.168.1.20"), NetPolicy.Source.PRIVATE);
        eq("public 8", NetPolicy.classify("8.8.8.8"), NetPolicy.Source.PUBLIC);
        eq("public 1", NetPolicy.classify("1.1.1.1"), NetPolicy.Source.PUBLIC);
        eq("public test", NetPolicy.classify("203.0.113.5"), NetPolicy.Source.PUBLIC);
        eq("garbage", NetPolicy.classify("not-an-ip"), NetPolicy.Source.PUBLIC);
        eq("null", NetPolicy.classify(null), NetPolicy.Source.PUBLIC);

        check("loopback needs no token",
                NetPolicy.allows(NetPolicy.Source.LOOPBACK, null, "abc"));
        check("public always denied",
                !NetPolicy.allows(NetPolicy.Source.PUBLIC, "abc", "abc"));
        check("private missing token",
                !NetPolicy.allows(NetPolicy.Source.PRIVATE, null, "abc"));
        check("private wrong token",
                !NetPolicy.allows(NetPolicy.Source.PRIVATE, "abd", "abc"));
        check("private right token",
                NetPolicy.allows(NetPolicy.Source.PRIVATE, "abc", "abc"));

        Map<String, String> h = new HashMap<>();
        h.put("authorization", "Bearer deadbeef");
        eq("bearer header", NetPolicy.bearer(h), "deadbeef");
        h.clear();
        h.put("x-phoneclip-token", " cafebabe ");
        eq("token header", NetPolicy.bearer(h), "cafebabe");
        h.clear();
        eq("no token header", NetPolicy.bearer(h), null);
    }

    static void protocol() throws Exception {
        String textOnly = "{\"model\":\"gemma-4-E2B-it\",\"messages\":"
                + "[{\"role\":\"user\",\"content\":\"你好\"}]}";
        OpenAIProtocol.ChatRequest r = OpenAIProtocol.parseChat(textOnly, ModelCatalog.S1_ID);
        eq("text-only text", r.text, "你好");
        check("text-only image null", r.image == null);
        eq("default max tokens", r.maxTokens, 256);
        check("default temperature", Math.abs(r.temperature - 0.2f) < 0.0001f);

        byte[] jpeg = new byte[] {(byte) 0xff, (byte) 0xd8, 1, 2, 3};
        String b64 = Base64.getEncoder().encodeToString(jpeg);
        String withImage = "{\"messages\":[{\"role\":\"user\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"描述\"},"
                + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/jpeg;base64,"
                + b64 + "\"}}]}]}";
        OpenAIProtocol.ChatRequest ri = OpenAIProtocol.parseChat(withImage, ModelCatalog.S1_ID);
        eq("image mime", ri.imageMime, "image/jpeg");
        check("image bytes", Arrays.equals(ri.image, jpeg));

        String png = Base64.getEncoder().encodeToString(new byte[] {9, 8, 7});
        String withPng = "{\"messages\":[{\"role\":\"user\",\"content\":["
                + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,"
                + png + "\"}},{\"type\":\"text\",\"text\":\"x\"}]}]}";
        eq("png mime", OpenAIProtocol.parseChat(withPng, ModelCatalog.S1_ID).imageMime, "image/png");

        expectCode("bad base64", 400, "invalid_request",
                "{\"messages\":[{\"role\":\"user\",\"content\":["
                        + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/jpeg;base64,@@@\"}}]}]}");
        expectCode("http image", 400, "image_url_unsupported",
                "{\"messages\":[{\"role\":\"user\",\"content\":["
                        + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"http://x/y.jpg\"}}]}]}");
        expectCode("file image", 400, "image_url_unsupported",
                "{\"messages\":[{\"role\":\"user\",\"content\":["
                        + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"file:///sdcard/a.jpg\"}}]}]}");
        expectCode("two images", 400, "too_many_images",
                "{\"messages\":[{\"role\":\"user\",\"content\":["
                        + "{\"type\":\"text\",\"text\":\"x\"},"
                        + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/jpeg;base64,"
                        + b64 + "\"}},"
                        + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/jpeg;base64,"
                        + b64 + "\"}}]}]}");
        expectCode("stream", 400, "stream_unsupported",
                "{\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}");
        expectCode("unknown part", 400, "invalid_request",
                "{\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"video\",\"x\":1}]}]}");
        expectCode("no messages", 400, "invalid_request", "{\"messages\":[]}");
        expectCode("last not user", 400, "invalid_request",
                "{\"messages\":[{\"role\":\"assistant\",\"content\":\"x\"}]}");
        expectCode("empty text", 400, "invalid_request",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"  \"}]}");
        expectCode("bad json", 400, "invalid_json", "{");
        expectCode("wrong model", 404, "model_not_found",
                "{\"model\":\"other\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}");

        OpenAIProtocol.ChatRequest clamp = OpenAIProtocol.parseChat(
                "{\"max_tokens\":9999,\"temperature\":5,"
                        + "\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}",
                ModelCatalog.S1_ID);
        eq("max tokens clamped", clamp.maxTokens, 1024);
        eq("temperature clamped", clamp.temperature, 2.0f);

        String resp = OpenAIProtocol.chatResponse(
                "chatcmpl-0123456789abcdef", ModelCatalog.S1_ID, "答案", "stop",
                1760000000L, 0, 0);
        org.json.JSONObject o = new org.json.JSONObject(resp);
        eq("response object", o.getString("object"), "chat.completion");
        eq("response content", o.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content"), "答案");
        check("response usage", o.has("usage"));

        String id = OpenAIProtocol.newCompletionId();
        check("completion id", id.matches("chatcmpl-[0-9a-f]{16}"));

        org.json.JSONObject models = new org.json.JSONObject(
                OpenAIProtocol.models(ModelCatalog.S1_ID));
        eq("models object", models.getString("object"), "list");
        eq("models id", models.getJSONArray("data").getJSONObject(0).getString("id"),
                ModelCatalog.S1_ID);

        org.json.JSONObject health = new org.json.JSONObject(
                OpenAIProtocol.health(ModelCatalog.S1_ID, "gpu", true, 8765, 12));
        check("health ok", health.getBoolean("ok"));
        eq("health port", health.getInt("port"), 8765);

        org.json.JSONObject err = new org.json.JSONObject(
                OpenAIProtocol.error("坏请求", "invalid_request"));
        eq("error code", err.getJSONObject("error").getString("code"), "invalid_request");
    }

    static void expectCode(String name, int status, String code, String body) {
        try {
            OpenAIProtocol.parseChat(body, ModelCatalog.S1_ID);
            check(name + " should throw", false);
        } catch (OpenAIProtocol.ApiException e) {
            check(name + " status " + e.status + " code " + e.code,
                    e.status == status && code.equals(e.code));
        } catch (Exception e) {
            check(name + " wrong exception " + e, false);
        }
    }

    static void modelStore() throws Exception {
        byte[] data = new byte[300_000];
        new java.util.Random(7).nextBytes(data);
        byte[] sha = java.security.MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder hex = new StringBuilder();
        for (byte b : sha) hex.append(String.format("%02x", b));

        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("modelstore");
        java.io.File dir = root.toFile();
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        final java.util.concurrent.atomic.AtomicLong rangeStart =
                new java.util.concurrent.atomic.AtomicLong(-1);
        server.createContext("/test.bin", ex -> {
            String range = ex.getRequestHeaders().getFirst("Range");
            long from = 0;
            if (range != null && range.startsWith("bytes=")) {
                from = Long.parseLong(range.substring(6, range.indexOf('-')).trim());
                rangeStart.set(from);
            }
            byte[] out = Arrays.copyOfRange(data, (int) from, data.length);
            if (from > 0) {
                ex.getResponseHeaders().add("Content-Range",
                        "bytes " + from + "-" + (data.length - 1) + "/" + data.length);
                ex.sendResponseHeaders(206, out.length);
            } else {
                ex.sendResponseHeaders(200, out.length);
            }
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.createContext("/slow.bin", ex -> {
            ex.sendResponseHeaders(200, data.length);
            java.io.OutputStream o = ex.getResponseBody();
            o.write(data, 0, 64 * 1024);
            o.flush();
            try {
                Thread.sleep(1200);
            } catch (InterruptedException ignored) {
            }
            o.write(data, 64 * 1024, data.length - 64 * 1024);
            o.close();
            ex.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/test.bin";
        try {
        ModelEntry local = new ModelEntry("test", "Test", "multimodal", "litertlm",
                "test.bin", data.length, hex.toString(), base, "Apache-2.0");

        ModelStore store = new ModelStore(dir, local);
        check("not installed initially", !store.isInstalled());
        try {
            store.download(false, () -> true, null);
            check("metered blocked", false);
        } catch (ModelStore.MeteredException expected) {
            check("metered blocked", true);
        }
        store.download(false, () -> false, null);
        check("downloaded", store.isInstalled());
        check("sha matches", ModelStore.sha256Of(store.file()).equals(hex.toString()));

        store.delete();
        check("deleted", !store.isInstalled());

        // resume: pre-create a .part with the first 100 bytes
        java.nio.file.Files.write(store.part().toPath(), Arrays.copyOf(data, 100));
        store.download(false, () -> false, null);
        check("resumed with range", rangeStart.get() == 100);
        check("resume result", Arrays.equals(
                java.nio.file.Files.readAllBytes(store.file().toPath()), data));

        // a server that ignores Range (200) must restart, not append
        store.delete();
        java.nio.file.Files.write(store.part().toPath(), Arrays.copyOf(data, 100));
        server.removeContext("/test.bin");
        server.createContext("/test.bin", ex -> {
            ex.sendResponseHeaders(200, data.length);
            ex.getResponseBody().write(data);
            ex.close();
        });
        store.download(false, () -> false, null);
        check("200 restarts", Arrays.equals(
                java.nio.file.Files.readAllBytes(store.file().toPath()), data));

        // corrupt download: SHA mismatch deletes the .part
        store.delete();
        ModelStore bad = new ModelStore(dir, new ModelEntry("bad", "Bad", "multimodal",
                "litertlm", "test.bin", data.length, "00" + hex.substring(2), base, "Apache-2.0"));
        try {
            bad.download(false, () -> false, null);
            check("sha mismatch throws", false);
        } catch (ModelStore.VerifyException expected) {
            check("sha mismatch throws", true);
        }
        check("sha mismatch deletes part", !bad.part().exists());

        // pause: callback returns false, .part survives.
        // The server stalls mid-body so at least two progress ticks fire; a 300 KB
        // localhost read otherwise completes inside one 1 s throttle window.
        ModelStore pause = new ModelStore(dir, new ModelEntry("slow", "Slow", "multimodal",
                "litertlm", "slow.bin", data.length, hex.toString(),
                base.replace("test.bin", "slow.bin"), "Apache-2.0"));
        pause.delete();
        try {
            pause.download(false, () -> false, (done, total) -> done < 100_000);
            check("pause throws", false);
        } catch (ModelStore.PausedException expected) {
            check("pause throws", true);
        }
        check("pause keeps part", pause.part().exists());
        check("pause stops early", pause.part().length() < data.length);
        pause.delete();

        // import: good and bad bytes
        ModelStore imp = new ModelStore(dir, local);
        imp.importFrom(new java.io.ByteArrayInputStream(data), null);
        check("import installed", imp.isInstalled());
        imp.delete();
        try {
            imp.importFrom(new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}), null);
            check("import sha mismatch throws", false);
        } catch (ModelStore.VerifyException expected) {
            check("import sha mismatch throws", true);
        }
        check("import mismatch leaves no file",
                !imp.file().exists() && !imp.part().exists());
        } finally {
            // The JDK HttpServer dispatcher is non-daemon: leaking it hangs the JVM
            // after main returns, with every assertion already printed.
            server.stop(0);
        }
    }

    static final class Fake implements ModelBackend {
        volatile boolean loaded, unloaded;
        volatile int loads;
        volatile long sleepMs;
        volatile Throwable loadError;
        volatile Throwable genError;
        volatile CountDownLatch entered;
        volatile CountDownLatch release;
        volatile byte[] lastImage;

        @Override public void load(ModelEntry entry) throws Exception {
            loads++;
            if (loadError instanceof Exception) throw (Exception) loadError;
            if (loadError instanceof Error) throw (Error) loadError;
            loaded = true;
            unloaded = false;
        }

        @Override public Out generate(Inference.Request r) throws Exception {
            lastImage = r.image;
            if (entered != null) entered.countDown();
            if (release != null) release.await();
            if (sleepMs > 0) Thread.sleep(sleepMs);
            if (genError instanceof Exception) throw (Exception) genError;
            if (genError instanceof Error) throw (Error) genError;
            return new Out("fake-answer", "stop");
        }

        @Override public void unload() { loaded = false; unloaded = true; }
        @Override public String name() { return "gpu"; }
        @Override public String runtime() { return "litertlm"; }
    }

    static Inference.Request req(String text) {
        return new Inference.Request.Builder().text(text).maxTokens(16).build();
    }

    static void inferenceState() throws Exception {
        Fake f = new Fake();
        Inference inf = Inference.forTest(f, ModelCatalog.S1);
        inf.setTimeoutsForTest(2000, 2000);
        eq("initial unloaded", inf.status().state, InferenceStatus.State.UNLOADED);
        eq("initial label", inf.status().label(), "未加载");

        Inference.Result r = inf.generate(req("hi"));
        eq("answer", r.text, "fake-answer");
        eq("finish", r.finishReason, "stop");
        eq("backend", r.backend, "gpu");
        eq("model", r.modelId, ModelCatalog.S1_ID);
        eq("loaded once", f.loads, 1);
        check("loaded flag", f.loaded);
        eq("ready label", inf.status().label(), "已加载 · GPU · :8765");

        inf.generate(req("again"));
        eq("no reload", f.loads, 1);

        inf.setIdleMillisForTest(100);
        inf.checkIdle(System.currentTimeMillis() + 1000);
        eq("idle unload", inf.status().state, InferenceStatus.State.UNLOADED);
        check("backend unloaded", f.unloaded);

        // load failure -> 503 model_not_found
        Fake missing = new Fake();
        missing.loadError = new java.io.FileNotFoundException("nope");
        Inference inf2 = Inference.forTest(missing, ModelCatalog.S1);
        inf2.setTimeoutsForTest(1000, 1000);
        try {
            inf2.generate(req("x"));
            check("missing model throws", false);
        } catch (Inference.InferenceException e) {
            check("missing model 503", e.status == 503 && "model_not_found".equals(e.code));
        }
        eq("missing state", inf2.status().state, InferenceStatus.State.FAILED);

        // generation error -> 503 engine_busy, engine unloaded
        Fake boom = new Fake();
        boom.genError = new OutOfMemoryError("boom");
        Inference inf3 = Inference.forTest(boom, ModelCatalog.S1);
        inf3.setTimeoutsForTest(1000, 1000);
        try {
            inf3.generate(req("x"));
            check("oom throws", false);
        } catch (Inference.InferenceException e) {
            check("oom 503", e.status == 503);
        }
        eq("oom failed", inf3.status().state, InferenceStatus.State.FAILED);
        check("oom unloaded", boom.unloaded);

        // timeout -> 504, then 503 while the stuck call is still running
        Fake slow = new Fake();
        slow.sleepMs = 3000;
        Inference inf4 = Inference.forTest(slow, ModelCatalog.S1);
        inf4.setTimeoutsForTest(1000, 100);
        try {
            inf4.generate(req("x"));
            check("timeout throws", false);
        } catch (Inference.InferenceException e) {
            check("timeout 504", e.status == 504 && "generation_timeout".equals(e.code));
        }
        eq("timeout failed", inf4.status().state, InferenceStatus.State.FAILED);
        try {
            inf4.generate(req("y"));
            check("stuck 503", false);
        } catch (Inference.InferenceException e) {
            check("stuck 503", e.status == 503 && "engine_busy".equals(e.code));
        }

        // queue: 1 running + 2 waiting, 4th is 429
        Fake gate = new Fake();
        gate.entered = new CountDownLatch(1);
        gate.release = new CountDownLatch(1);
        Inference inf5 = Inference.forTest(gate, ModelCatalog.S1);
        inf5.setTimeoutsForTest(5000, 10000);
        Thread a = new Thread(() -> { try { inf5.generate(req("a")); } catch (Exception ignored) {} });
        Thread b = new Thread(() -> { try { inf5.generate(req("b")); } catch (Exception ignored) {} });
        Thread c = new Thread(() -> { try { inf5.generate(req("c")); } catch (Exception ignored) {} });
        a.start();
        gate.entered.await();
        b.start();
        c.start();
        long deadline = System.currentTimeMillis() + 2000;
        while (inf5.availableSlots() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
        eq("queue full slots", inf5.availableSlots(), 0);
        try {
            inf5.generate(req("d"));
            check("queue full throws", false);
        } catch (Inference.InferenceException e) {
            check("queue full 429", e.status == 429 && "queue_full".equals(e.code));
        }
        gate.release.countDown();
        a.join(5000);
        b.join(5000);
        c.join(5000);
    }

    static LocalApi.HttpRequest http(String method, String path, String peer,
                                     String token, String body) {
        Map<String, String> h = new HashMap<>();
        if (token != null) h.put("authorization", "Bearer " + token);
        byte[] bytes = body == null ? new byte[0]
                : body.getBytes(StandardCharsets.UTF_8);
        if (body != null) h.put("content-length", String.valueOf(bytes.length));
        return new LocalApi.HttpRequest(method, path, peer, h, bytes);
    }

    static void localApi() throws Exception {
        Fake f = new Fake();
        Inference inf = Inference.forTest(f, ModelCatalog.S1);
        inf.setTimeoutsForTest(2000, 2000);
        String token = "0123456789abcdef0123456789abcdef";
        long t0 = System.currentTimeMillis();

        LocalApi.HttpResponse h = LocalApi.dispatch(
                http("GET", "/health", "127.0.0.1", null, null),
                inf, token, ModelCatalog.S1_ID, t0);
        eq("health 200", h.status, 200);
        check("health body", new String(h.body, StandardCharsets.UTF_8)
                .contains("\"ok\":true"));

        h = LocalApi.dispatch(http("GET", "/v1/models", "100.64.0.10", token, null),
                inf, token, ModelCatalog.S1_ID, t0);
        eq("models 200", h.status, 200);

        h = LocalApi.dispatch(http("GET", "/health", "8.8.8.8", token, null),
                inf, token, ModelCatalog.S1_ID, t0);
        eq("public 403", h.status, 403);

        h = LocalApi.dispatch(http("GET", "/health", "192.168.1.20", null, null),
                inf, token, ModelCatalog.S1_ID, t0);
        eq("private no token 401", h.status, 401);

        h = LocalApi.dispatch(http("GET", "/health", "192.168.1.20", "wrong", null),
                inf, token, ModelCatalog.S1_ID, t0);
        eq("private wrong token 401", h.status, 401);

        String chat = "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        h = LocalApi.dispatch(http("POST", "/v1/chat/completions", "127.0.0.1", null, chat),
                inf, token, ModelCatalog.S1_ID, t0);
        eq("chat 200", h.status, 200);
        String body = new String(h.body, StandardCharsets.UTF_8);
        check("chat content", body.contains("\"content\":\"fake-answer\""));

        h = LocalApi.dispatch(http("POST", "/v1/chat/completions", "127.0.0.1", null,
                        "{\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}"),
                inf, token, ModelCatalog.S1_ID, t0);
        eq("stream 400", h.status, 400);

        h = LocalApi.dispatch(http("POST", "/nope", "127.0.0.1", null, "{}"),
                inf, token, ModelCatalog.S1_ID, t0);
        eq("unknown 404", h.status, 404);

        // Screen time is intentionally local-only in v1: no HTTP surface.
        h = LocalApi.dispatch(http("GET", "/v1/screentime/status", "127.0.0.1", token, null),
                inf, token, ModelCatalog.S1_ID, t0);
        eq("screentime route absent", h.status, 404);

        h = LocalApi.dispatch(new LocalApi.HttpRequest("POST", "/v1/chat/completions",
                        "127.0.0.1", new HashMap<>(),
                        new byte[OpenAIProtocol.MAX_BODY + 1]),
                inf, token, ModelCatalog.S1_ID, t0);
        eq("too large 413", h.status, 413);

        // socket round trip: framing + accept loop
        LocalApi api = new LocalApi(inf, token, ModelCatalog.S1_ID);
        api.start();
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", LocalApi.PORT)) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(
                    "GET /health HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = s.getInputStream().read(buf)) > 0) out.write(buf, 0, n);
            String raw = out.toString("UTF-8");
            check("socket 200", raw.startsWith("HTTP/1.1 200 "));
            check("socket body", raw.contains("\"ok\":true"));
            check("socket close", raw.contains("Connection: close"));
        } finally {
            api.stop();
        }
    }
}
