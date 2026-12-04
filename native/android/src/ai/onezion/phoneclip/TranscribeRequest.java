package ai.onezion.phoneclip;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-Java builders for the three OpenAI-compatible request shapes:
 *
 *  - {@code mac-relay}: multipart POST {Mac}/v1/asr/transcriptions, forwarded
 *    by the OneZion Mac app to its loopback ASR gateway (no provider key);
 *  - {@code transcriptions}: multipart POST {base}/audio/transcriptions;
 *  - {@code chat-audio}: JSON POST {base}/chat/completions with an
 *    {@code input_audio} content part (base64 WAV).
 *
 * Bodies are streamed from the chunk file ({@link Body}): only the small text
 * parts are held in memory, and {@link Body#length()} is the exact byte count
 * the senders announce as a fixed Content-Length.
 *
 * The provider API key lives only in the Authorization header value. The Mac
 * relay authenticates with the existing X-PhoneClip-Token helper instead.
 * Request.toString() deliberately omits headers and bodies so it is safe to
 * log; callers must not log the body, the audio, or the transcript text.
 */
final class TranscribeRequest {
    static final String MODE_MAC_RELAY = "mac-relay";
    static final String MODE_TRANSCRIPTIONS = "transcriptions";
    static final String MODE_CHAT_AUDIO = "chat-audio";

    /** Whisper model behind the owner's Magpie gateway; used when tModel is empty. */
    static final String DEFAULT_MAC_MODEL = "groq/whisper-large-v3";

    /** Fixed instruction for the chat-audio shape. */
    static final String CHAT_INSTRUCTION =
            "Transcribe this audio verbatim. Output only the spoken words in their "
                    + "original language. Do not summarize, translate, or add commentary.";

    private TranscribeRequest() {}

    /** A request body written straight from the chunk file. */
    interface Body {
        /** Exact number of bytes {@link #writeTo} will write. */
        long length();

        void writeTo(OutputStream out) throws IOException;
    }

    static final class Request {
        final String url;
        final String contentType;
        final Body body;
        final Map<String, String> headers;

        Request(String url, String contentType, Body body, Map<String, String> headers) {
            this.url = url;
            this.contentType = contentType;
            this.body = body;
            this.headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        }

        String host() {
            return hostOf(url);
        }

        @Override public String toString() {
            return "Request{url=" + url + ", contentType=" + contentType
                    + ", bodyBytes=" + body.length() + "}";
        }
    }

    static Request transcriptions(String base, String key, String model, String language,
                                  String prompt, String fileName, String mime, File audio)
            throws IOException {
        String boundary = "----OneZion" + Long.toHexString(System.nanoTime());
        Body body = multipartBody(boundary, model, language, prompt, fileName, mime, audio);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "multipart/form-data; boundary=" + boundary);
        if (key != null && !key.isEmpty()) headers.put("Authorization", "Bearer " + key);
        return new Request(join(base, "/audio/transcriptions"),
                "multipart/form-data; boundary=" + boundary, body, headers);
    }

    static Request macRelay(String macBase, String model, String language, String prompt,
                            String fileName, String mime, File audio) throws IOException {
        String boundary = "----OneZion" + Long.toHexString(System.nanoTime());
        Body body = multipartBody(boundary, model, language, prompt, fileName, mime, audio);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "multipart/form-data; boundary=" + boundary);
        return new Request(join(macBase, "/v1/asr/transcriptions"),
                "multipart/form-data; boundary=" + boundary, body, headers);
    }

    static Request chatAudio(String base, String key, String model, File wav)
            throws IOException {
        Body body = chatBody(model, wav);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json; charset=utf-8");
        if (key != null && !key.isEmpty()) headers.put("Authorization", "Bearer " + key);
        return new Request(join(base, "/chat/completions"),
                "application/json; charset=utf-8", body, headers);
    }

    /** Padded base64 length of {@code bytes} input bytes, no line breaks. */
    static long base64Length(long bytes) {
        return 4 * ((bytes + 2) / 3);
    }

    /**
     * multipart/form-data with the chunk file as the last part. The text parts
     * and the file-part header are small and prebuilt; the file is streamed,
     * so length() = head + file length + tail is known before the first byte.
     */
    static Body multipartBody(String boundary, String model, String language,
                              String prompt, String fileName, String mime, File audio)
            throws IOException {
        final long fileLength = chunkLength(audio);
        StringBuilder head = new StringBuilder();
        head.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"model\"\r\n\r\n")
                .append(model).append("\r\n");
        head.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"response_format\"\r\n\r\n")
                .append("verbose_json\r\n");
        String lang = language == null ? "" : language.trim();
        if (!lang.isEmpty()) {
            head.append("--").append(boundary).append("\r\n")
                    .append("Content-Disposition: form-data; name=\"language\"\r\n\r\n")
                    .append(lang).append("\r\n");
        }
        String hint = prompt == null ? "" : prompt.trim();
        if (!hint.isEmpty()) {
            head.append("--").append(boundary).append("\r\n")
                    .append("Content-Disposition: form-data; name=\"prompt\"\r\n\r\n")
                    .append(hint).append("\r\n");
        }
        String safeName = headerSafe(fileName == null || fileName.isEmpty()
                ? "audio.wav" : fileName);
        String safeMime = headerSafe(mime == null || mime.isEmpty()
                ? "application/octet-stream" : mime);
        head.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"file\"; filename=\"")
                .append(safeName).append("\"\r\n")
                .append("Content-Type: ").append(safeMime).append("\r\n\r\n");
        final byte[] headBytes = head.toString().getBytes(StandardCharsets.UTF_8);
        final byte[] tailBytes = ("\r\n--" + boundary + "--\r\n")
                .getBytes(StandardCharsets.UTF_8);
        final File file = audio;
        return new Body() {
            @Override public long length() {
                return headBytes.length + fileLength + tailBytes.length;
            }

            @Override public void writeTo(OutputStream out) throws IOException {
                out.write(headBytes);
                copyExactly(file, fileLength, out);
                out.write(tailBytes);
            }
        };
    }

    /**
     * chat-audio JSON with the WAV base64-encoded while it streams. The base64
     * length of n bytes is 4 * ceil(n / 3) (padded, no line breaks), so
     * length() is exact without encoding anything up front.
     */
    static Body chatBody(String model, File wav) throws IOException {
        final long fileLength = chunkLength(wav);
        final byte[] headBytes = ("{\"model\":" + quote(model)
                + ",\"messages\":[{\"role\":\"user\",\"content\":["
                + "{\"type\":\"text\",\"text\":" + quote(CHAT_INSTRUCTION) + "},"
                + "{\"type\":\"input_audio\",\"input_audio\":{\"data\":\"")
                .getBytes(StandardCharsets.UTF_8);
        final byte[] tailBytes = "\",\"format\":\"wav\"}}]}],\"temperature\":0}"
                .getBytes(StandardCharsets.UTF_8);
        final File file = wav;
        return new Body() {
            @Override public long length() {
                return headBytes.length + base64Length(fileLength) + tailBytes.length;
            }

            @Override public void writeTo(OutputStream out) throws IOException {
                out.write(headBytes);
                OutputStream encoder = Base64.getEncoder().wrap(new KeepOpen(out));
                copyExactly(file, fileLength, encoder);
                encoder.close(); // writes the final quantum + padding, keeps out open
                out.write(tailBytes);
            }
        };
    }

    private static long chunkLength(File f) throws IOException {
        long length = f == null ? 0 : f.length();
        if (length <= 0) throw new IOException("分段文件为空");
        return length;
    }

    /**
     * Copies exactly {@code length} bytes. A chunk that shrank or grew after
     * its length was taken would break the announced Content-Length, so it
     * fails here instead of sending a malformed request.
     */
    private static void copyExactly(File f, long length, OutputStream out) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[COPY_BUFFER];
            long left = length;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) throw new IOException("分段文件读取不完整");
                out.write(buf, 0, n);
                left -= n;
            }
            if (in.read() >= 0) throw new IOException("分段文件长度已变化");
        }
    }

    private static final int COPY_BUFFER = 64 * 1024;

    /** Lets the Base64 stream flush its padding on close without closing the socket. */
    private static final class KeepOpen extends OutputStream {
        private final OutputStream out;

        KeepOpen(OutputStream out) {
            this.out = out;
        }

        @Override public void write(int b) throws IOException {
            out.write(b);
        }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
        }

        @Override public void flush() throws IOException {
            out.flush();
        }

        @Override public void close() {
            // the caller owns the underlying stream
        }
    }

    static String hostOf(String url) {
        try {
            String host = new URI(url).getHost();
            return host == null ? "" : host;
        } catch (Exception e) {
            return "";
        }
    }

    private static String join(String base, String path) {
        String b = base == null ? "" : base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b + path;
    }

    private static String headerSafe(String value) {
        return value.replace("\r", "_").replace("\n", "_").replace("\"", "_");
    }

    private static String quote(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder(s.length() + 16);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        b.append('"');
        return b.toString();
    }
}
