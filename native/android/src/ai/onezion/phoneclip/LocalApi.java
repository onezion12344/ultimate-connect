package ai.onezion.phoneclip;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Minimal HTTP/1.1 server: auth, dispatch, framing. No keep-alive. */
final class LocalApi {
    static final int PORT = 8765;
    static final int MAX_BODY = OpenAIProtocol.MAX_BODY;
    private static final int MAX_HEADERS = 8 * 1024;
    private static final String CT_JSON = "application/json; charset=utf-8";

    static final class HttpRequest {
        final String method;
        final String path;
        final String peer;
        final Map<String, String> headers;
        final byte[] body;

        HttpRequest(String method, String path, String peer,
                    Map<String, String> headers, byte[] body) {
            this.method = method;
            this.path = path;
            this.peer = peer;
            this.headers = headers;
            this.body = body == null ? new byte[0] : body;
        }
    }

    static final class HttpResponse {
        final int status;
        final byte[] body;
        final Map<String, String> headers = new LinkedHashMap<>();

        HttpResponse(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }

        static HttpResponse json(int status, String body) {
            return new HttpResponse(status, body.getBytes(StandardCharsets.UTF_8));
        }

        static HttpResponse error(int status, String code, String message) {
            HttpResponse h = json(status, OpenAIProtocol.error(message, code));
            if (status == 429 || status == 503) h.headers.put("Retry-After", "5");
            return h;
        }
    }

    static final class HttpError extends Exception {
        final int status;
        final String code;

        HttpError(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    private final Inference inf;
    private final String token;
    private final String modelId;
    private final long startedAtMs = System.currentTimeMillis();
    private volatile ServerSocket server;
    private volatile boolean running;
    private volatile int boundPort;
    private Thread acceptThread;
    private ExecutorService handlers;

    LocalApi(Inference inf, String token, String modelId) {
        this.inf = inf;
        this.token = token;
        this.modelId = modelId;
    }

    synchronized void start() throws IOException {
        if (running) return;
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress("0.0.0.0", PORT));
        server = s;
        boundPort = s.getLocalPort();
        running = true;
        handlers = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "infer-http");
            t.setDaemon(true);
            return t;
        });
        acceptThread = new Thread(this::acceptLoop, "infer-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    synchronized void stop() {
        running = false;
        ServerSocket s = server;
        server = null;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
        if (handlers != null) {
            handlers.shutdownNow();
            handlers = null;
        }
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
    }

    boolean isRunning() { return running; }

    int port() { return boundPort; }

    private void acceptLoop() {
        while (running) {
            ServerSocket s = server;
            if (s == null) return;
            try {
                Socket socket = s.accept();
                ExecutorService pool = handlers;
                if (pool == null || !running) {
                    socket.close();
                    return;
                }
                pool.execute(() -> serve(socket));
            } catch (IOException e) {
                if (running) log("accept: " + e);
            }
        }
    }

    private void serve(Socket socket) {
        long start = System.currentTimeMillis();
        String method = "?";
        String path = "?";
        HttpResponse response;
        try {
            socket.setSoTimeout(30_000);
            HttpRequest req;
            try {
                req = read(socket);
            } catch (HttpError e) {
                write(socket, HttpResponse.error(e.status, e.code, e.getMessage()));
                return;
            }
            method = req.method;
            path = stripQuery(req.path);
            response = dispatch(req, inf, token, modelId, startedAtMs);
            write(socket, response);
            log("api " + method + " " + path + " " + response.status + " "
                    + response.body.length + " " + (System.currentTimeMillis() - start) + "ms");
        } catch (Exception e) {
            response = HttpResponse.error(400, "invalid_request", "请求无法解析");
            try { write(socket, response); } catch (Exception ignored) {}
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    static HttpResponse dispatch(HttpRequest req, Inference inf, String token,
                                 String modelId, long startedAtMs) {
        NetPolicy.Source source = NetPolicy.classify(req.peer);
        if (source == NetPolicy.Source.PUBLIC) {
            return HttpResponse.error(403, "source_forbidden", "仅允许本机或私有网络访问");
        }
        if (!NetPolicy.allows(source, NetPolicy.bearer(req.headers), token)) {
            return HttpResponse.error(401, "unauthorized", "缺少或错误的推理 token");
        }

        String path = stripQuery(req.path);
        if ("GET".equals(req.method) && "/health".equals(path)) {
            InferenceStatus st = inf.status();
            long up = (System.currentTimeMillis() - startedAtMs) / 1000;
            return HttpResponse.json(200,
                    OpenAIProtocol.health(modelId, st.backend, st.loaded(), PORT, up));
        }
        if ("GET".equals(req.method) && "/v1/models".equals(path)) {
            return HttpResponse.json(200, OpenAIProtocol.models(modelId));
        }
        if ("POST".equals(req.method) && "/v1/chat/completions".equals(path)) {
            if (req.body.length > MAX_BODY) {
                return HttpResponse.error(413, "payload_too_large", "请求体超过 16 MB");
            }
            try {
                OpenAIProtocol.ChatRequest cr = OpenAIProtocol.parseChat(
                        new String(req.body, StandardCharsets.UTF_8), modelId);
                Inference.Result r = inf.generate(new Inference.Request.Builder()
                        .text(cr.text)
                        .image(cr.image, cr.imageMime)
                        .maxTokens(cr.maxTokens)
                        .temperature(cr.temperature)
                        .build());
                return HttpResponse.json(200, OpenAIProtocol.chatResponse(
                        OpenAIProtocol.newCompletionId(), modelId, r.text, r.finishReason,
                        System.currentTimeMillis() / 1000, r.promptTokens, r.completionTokens));
            } catch (OpenAIProtocol.ApiException e) {
                return HttpResponse.error(e.status, e.code, e.getMessage());
            } catch (Inference.InferenceException e) {
                return HttpResponse.error(e.status, e.code, e.getMessage());
            }
        }
        return HttpResponse.error(404, "not_found", "未知路径");
    }

    private static HttpRequest read(Socket socket) throws IOException, HttpError {
        InputStream in = new BufferedInputStream(socket.getInputStream());
        String line = readLine(in, MAX_HEADERS);
        if (line == null || line.isEmpty()) throw new HttpError(400, "invalid_request", "空请求");
        String[] parts = line.split(" ");
        if (parts.length < 3) throw new HttpError(400, "invalid_request", "请求行不合法");
        String method = parts[0];
        String path = parts[1];

        Map<String, String> headers = new LinkedHashMap<>();
        int headerBytes = 0;
        while (true) {
            String h = readLine(in, MAX_HEADERS);
            if (h == null) throw new HttpError(400, "invalid_request", "请求头不完整");
            headerBytes += h.length() + 2;
            if (headerBytes > MAX_HEADERS) {
                throw new HttpError(400, "invalid_request", "请求头过大");
            }
            if (h.isEmpty()) break;
            int colon = h.indexOf(':');
            if (colon > 0) {
                headers.put(h.substring(0, colon).trim().toLowerCase(Locale.US),
                        h.substring(colon + 1).trim());
            }
        }
        if (headers.containsKey("transfer-encoding")) {
            throw new HttpError(411, "length_required", "需要 Content-Length");
        }
        byte[] body = new byte[0];
        if ("POST".equals(method)) {
            String cl = headers.get("content-length");
            if (cl == null) throw new HttpError(411, "length_required", "需要 Content-Length");
            long length;
            try {
                length = Long.parseLong(cl);
            } catch (NumberFormatException e) {
                throw new HttpError(400, "invalid_request", "Content-Length 不合法");
            }
            if (length < 0) throw new HttpError(400, "invalid_request", "Content-Length 不合法");
            if (length > MAX_BODY) {
                throw new HttpError(413, "payload_too_large", "请求体超过 16 MB");
            }
            body = new byte[(int) length];
            int off = 0;
            while (off < length) {
                int n = in.read(body, off, (int) length - off);
                if (n < 0) throw new HttpError(400, "invalid_request", "请求体不完整");
                off += n;
            }
        }
        return new HttpRequest(method, path, socket.getInetAddress().getHostAddress(),
                headers, body);
    }

    private static String readLine(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] bytes = out.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') len--;
                return new String(bytes, 0, len, StandardCharsets.US_ASCII);
            }
            out.write(b);
            if (out.size() > limit) throw new IOException("line too long");
        }
        return out.size() == 0 ? null : out.toString("US-ASCII");
    }

    private static void write(Socket socket, HttpResponse response) throws IOException {
        OutputStream out = socket.getOutputStream();
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(response.status).append(' ')
                .append(reason(response.status)).append("\r\n");
        h.append("Content-Type: ").append(CT_JSON).append("\r\n");
        h.append("Content-Length: ").append(response.body.length).append("\r\n");
        h.append("Connection: close\r\n");
        for (Map.Entry<String, String> e : response.headers.entrySet()) {
            h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        h.append("\r\n");
        out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(response.body);
        out.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 411: return "Length Required";
            case 413: return "Payload Too Large";
            case 429: return "Too Many Requests";
            case 503: return "Service Unavailable";
            case 504: return "Gateway Timeout";
            default: return "Error";
        }
    }

    private static String stripQuery(String path) {
        int q = path.indexOf('?');
        return q < 0 ? path : path.substring(0, q);
    }

    private static void log(String message) {
        try {
            android.util.Log.i("PhoneClip", message);
        } catch (Throwable ignored) {
        }
    }
}
