package ai.onezion.phoneclip;

import java.io.File;

/**
 * One chunk file -> parsed transcription result. The verbose_json shape yields
 * sentence-level sub-segments; chat-audio yields one text piece.
 *
 * Implementations stream the chunk file into the request body (see
 * {@link TranscribeRequest.Body}); none of them reads the chunk into memory.
 * The mode -> implementation choice lives in {@link TranscribeJob} so this
 * interface stays free of org.json and host-testable.
 */
interface SegmentTranscriber {
    VerboseJson.Result transcribe(File chunk) throws Exception;
}
