package ai.onezion.phoneclip;

import java.io.File;
import java.util.Locale;

/**
 * Pure naming policy for a chunk upload. The encoder outcome decides AAC-LC
 * m4a vs WAV fallback, and the multipart filename/content-type must match the
 * bytes on disk. chat-audio stays WAV because its input_audio part has no m4a
 * form.
 */
final class ChunkFile {
    private ChunkFile() {}

    static final class Choice {
        final String name;
        final String mime;

        Choice(String name, String mime) {
            this.name = name;
            this.mime = mime;
        }
    }

    static Choice forIndex(int index, boolean aac) {
        return aac
                ? new Choice(name(index, true), "audio/mp4")
                : new Choice(name(index, false), "audio/wav");
    }

    static String name(int index, boolean aac) {
        return String.format(Locale.US, "chunk-%04d.%s", index, aac ? "m4a" : "wav");
    }

    /**
     * Whether to spend an AAC encode on this chunk. Chunk 0 is short (20-45 s,
     * ~1 MB as WAV) and is what the owner waits on, so it goes up as WAV
     * immediately; later chunks are long and gain the most from m4a.
     * chat-audio never encodes (input_audio has no m4a form).
     */
    static boolean tryAac(String mode, int index) {
        return index > 0 && !TranscribeRequest.MODE_CHAT_AUDIO.equals(mode);
    }

    /** AAC is used only when the encoder succeeded and the mode can take m4a. */
    static boolean useAac(String mode, int index, boolean encoderOk) {
        return encoderOk && tryAac(mode, index);
    }

    static String mimeOf(File file) {
        return file != null && file.getName().endsWith(".m4a") ? "audio/mp4" : "audio/wav";
    }
}
