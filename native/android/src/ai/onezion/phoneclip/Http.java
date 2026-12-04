package ai.onezion.phoneclip;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

final class Http {
    private static final int TIMEOUT_MS = 15000;

    static String getTextOrNull(String url, String token) throws IOException {
        return getTextOrNull(url, token, TIMEOUT_MS);
    }

    static String getTextOrNull(String url, String token, int readTimeoutMs) throws IOException {
        return pollText(url, token, readTimeoutMs, null);
    }

    /** Handle to the live connection of an in-flight request, for watchdog aborts. */
    static final class ConnRef {
        volatile HttpURLConnection conn;
    }

    /**
     * GET that publishes its live connection to {@code ref} so a watchdog thread can
     * abort it with disconnect(); identical to {@link #getTextOrNull} otherwise.
     */
    static String pollText(String url, String token, int readTimeoutMs, ConnRef ref)
            throws IOException {
        HttpURLConnection c = open(url, token, "GET", readTimeoutMs);
        if (ref != null) ref.conn = c;
        try {
            int code = c.getResponseCode();
            if (code == 204) return null;
            InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            String body = new String(readAll(in), StandardCharsets.UTF_8);
            if (code >= 400) throw new IOException("HTTP " + code + ": " + body);
            return body;
        } finally {
            // Only clear our own handle: a previous attempt's worker can finish
            // late and must not clobber the next attempt's live connection.
            if (ref != null && ref.conn == c) ref.conn = null;
            c.disconnect();
        }
    }

    static byte[] getBytes(String url, String token) throws IOException {
        HttpURLConnection c = open(url, token, "GET");
        try {
            int code = c.getResponseCode();
            InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            byte[] body = readAll(in);
            if (code >= 400) throw new IOException("HTTP " + code);
            return body;
        } finally {
            c.disconnect();
        }
    }

    /** Stream a GET response into {@code out}; the body is never held in memory. */
    static long getToStream(String url, String token, OutputStream out) throws IOException {
        HttpURLConnection c = open(url, token, "GET", 120000);
        try {
            int code = c.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[65536];
                long total = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                }
                return total;
            }
        } finally {
            c.disconnect();
        }
    }

    /** Download straight to a file; returns bytes written. */
    static long getToFile(String url, String token, File dst) throws IOException {
        try (FileOutputStream out = new FileOutputStream(dst)) {
            return getToStream(url, token, out);
        }
    }

    static String post(String url, String token, String contentType, byte[] body)
            throws IOException {
        HttpURLConnection c = open(url, token, "POST");
        try {
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            c.setRequestProperty("Content-Type", contentType);
            try (OutputStream out = c.getOutputStream()) {
                out.write(body);
            }
            int code = c.getResponseCode();
            InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            String response = new String(readAll(in), StandardCharsets.UTF_8);
            if (code >= 400) throw new IOException("HTTP " + code + ": " + response);
            return response;
        } finally {
            c.disconnect();
        }
    }

    /** Non-2xx from the Mac relay; the response body is deliberately discarded. */
    static final class MacHttpError extends IOException {
        final int code;
        final Map<String, String> headers;

        MacHttpError(int code, Map<String, String> headers) {
            super("HTTP " + code);
            this.code = code;
            this.headers = headers == null
                    ? java.util.Collections.emptyMap() : headers;
        }
    }

    /**
     * POST to the OneZion Mac app with the same X-PhoneClip-Token auth used by
     * syncToMac and the /v1/file calls, and a caller-supplied read timeout.
     * Unlike {@link #post} the error body is never kept: relay responses may
     * carry transcript text and must not reach a log or an exception message.
     * Rate-limit headers are kept on the error for the 429 backoff policy.
     *
     * The body is streamed with a fixed Content-Length taken from
     * {@code body.length()}; it is never buffered whole.
     */
    static String postMac(String url, String token, String contentType,
                          TranscribeRequest.Body body, int readTimeoutMs) throws IOException {
        HttpURLConnection c = open(url, token, "POST", readTimeoutMs);
        try {
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length());
            c.setRequestProperty("Content-Type", contentType);
            try (OutputStream out = c.getOutputStream()) {
                body.writeTo(out);
            }
            int code = c.getResponseCode();
            if (code >= 400) throw new MacHttpError(code, rateLimitHeaders(c));
            return new String(readAll(c.getInputStream()), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    /** Only the headers the 429 policy needs; names are canonicalised. */
    static Map<String, String> rateLimitHeaders(HttpURLConnection c) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        String retry = c.getHeaderField("Retry-After");
        if (retry != null) out.put("Retry-After", retry);
        String reset = c.getHeaderField("x-ratelimit-reset-requests");
        if (reset != null) out.put("x-ratelimit-reset-requests", reset);
        return out;
    }

    static void postStream(String url, String token, String contentType,
                           InputStream in, long length) throws IOException {
        HttpURLConnection c = open(url, token, "POST");
        try {
            c.setDoOutput(true);
            if (length > 0) c.setFixedLengthStreamingMode(length);
            else c.setChunkedStreamingMode(65536);
            c.setRequestProperty("Content-Type", contentType);
            try (OutputStream out = c.getOutputStream()) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                in.close();
            }
            int code = c.getResponseCode();
            if (code >= 400) {
                throw new IOException("HTTP " + code + ": "
                        + new String(readAll(c.getErrorStream()), StandardCharsets.UTF_8));
            }
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url, String token, String method) throws IOException {
        return open(url, token, method, TIMEOUT_MS);
    }

    private static HttpURLConnection open(String url, String token, String method,
                                          int readTimeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(readTimeoutMs);
        c.setUseCaches(false);
        if (token != null && !token.isEmpty()) {
            c.setRequestProperty("X-PhoneClip-Token", token);
        }
        return c;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        try (InputStream src = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = src.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }
}
