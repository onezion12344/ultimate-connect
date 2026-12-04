package ai.onezion.phoneclip;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * POSTs a {@link TranscribeRequest.Request} without ever logging the key,
 * request body, audio or transcript text. Error bodies are discarded for the
 * same reason; callers get the numeric status instead.
 */
final class TranscribeHttp {
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 600000;

    static final class HttpStatus extends Exception {
        final int code;
        final java.util.Map<String, String> headers;

        HttpStatus(int code, java.util.Map<String, String> headers) {
            super("HTTP " + code);
            this.code = code;
            this.headers = headers == null
                    ? java.util.Collections.emptyMap() : headers;
        }

        HttpStatus(int code) {
            this(code, java.util.Collections.emptyMap());
        }
    }

    private TranscribeHttp() {}

    static String post(TranscribeRequest.Request request) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(request.url).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setUseCaches(false);
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            // Fixed length: the connection streams the body as it is written
            // instead of buffering it to learn its size.
            c.setFixedLengthStreamingMode(request.body.length());
            for (java.util.Map.Entry<String, String> e : request.headers.entrySet()) {
                c.setRequestProperty(e.getKey(), e.getValue());
            }
            try (OutputStream out = c.getOutputStream()) {
                request.body.writeTo(out);
            }
            int code = c.getResponseCode();
            if (code >= 400) throw new HttpStatus(code, Http.rateLimitHeaders(c));
            return readAll(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream src = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = src.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
