package ai.onezion.phoneclip;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

/**
 * Default route: multipart through the OneZion Mac app at
 * {Mac}/v1/asr/transcriptions. The Mac forwards the bytes unchanged to its
 * loopback ASR gateway, so the phone holds no provider key.
 *
 * Auth is the existing Mac token (X-PhoneClip-Token via Http.postMac), not
 * tKey. A connection-level failure becomes an IOException whose message is
 * shown as 「连不上 Mac」; the job retries it like any other IOException.
 * The chunk file is streamed into the request with a fixed Content-Length.
 */
final class MacRelaySegmentTranscriber implements SegmentTranscriber {
    /** A 360 s chunk can take a while upstream; the Mac relay caps upstream at 120 s. */
    private static final int READ_TIMEOUT_MS = 600000;

    private final String server;
    private final String token;
    private final String model;
    private final String language;
    private final String prompt;

    MacRelaySegmentTranscriber(String server, String token, String model,
                               String language, String prompt) {
        this.server = server;
        this.token = token;
        this.model = model;
        this.language = language;
        this.prompt = prompt;
    }

    @Override public VerboseJson.Result transcribe(File chunk) throws Exception {
        TranscribeRequest.Request request = TranscribeRequest.macRelay(
                server, model, language, prompt, chunk.getName(),
                ChunkFile.mimeOf(chunk), chunk);
        final String body;
        try {
            body = Http.postMac(request.url, token, request.contentType,
                    request.body, READ_TIMEOUT_MS);
        } catch (ConnectException | SocketTimeoutException | UnknownHostException e) {
            throw new IOException("连不上 Mac", e);
        }
        return VerboseJson.parse(body);
    }
}
