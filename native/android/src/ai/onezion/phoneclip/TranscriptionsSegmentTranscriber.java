package ai.onezion.phoneclip;

import java.io.File;

/**
 * multipart POST {base}/audio/transcriptions (the existing OpenAI shape),
 * requesting verbose_json so the result can carry sentence-level timestamps.
 */
final class TranscriptionsSegmentTranscriber implements SegmentTranscriber {
    private final String base;
    private final String key;
    private final String model;
    private final String language;
    private final String prompt;

    TranscriptionsSegmentTranscriber(String base, String key, String model,
                                     String language, String prompt) {
        this.base = base;
        this.key = key;
        this.model = model;
        this.language = language;
        this.prompt = prompt;
    }

    @Override public VerboseJson.Result transcribe(File chunk) throws Exception {
        TranscribeRequest.Request request = TranscribeRequest.transcriptions(
                base, key, model, language, prompt, chunk.getName(),
                ChunkFile.mimeOf(chunk), chunk);
        return VerboseJson.parse(TranscribeHttp.post(request));
    }
}
