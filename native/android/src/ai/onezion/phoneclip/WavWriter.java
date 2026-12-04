package ai.onezion.phoneclip;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Minimal RIFF/WAVE writer: 44-byte header + PCM16LE. Pure Java so the header
 * layout is host-testable.
 */
final class WavWriter {
    static final int SAMPLE_RATE = 16000;
    static final int CHANNELS = 1;
    static final int BITS = 16;

    private WavWriter() {}

    /**
     * Canonical 44-byte RIFF header for the given layout.
     *
     * @param dataBytes size of the PCM payload, not counting this header
     */
    static byte[] header(int sampleRate, int channels, int bitsPerSample, int dataBytes) {
        int blockAlign = channels * bitsPerSample / 8;
        int byteRate = sampleRate * blockAlign;
        ByteBuffer b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        putAscii(b, "RIFF");
        b.putInt(36 + dataBytes);
        putAscii(b, "WAVE");
        putAscii(b, "fmt ");
        b.putInt(16);                       // PCM fmt chunk size
        b.putShort((short) 1);              // format: PCM
        b.putShort((short) channels);
        b.putInt(sampleRate);
        b.putInt(byteRate);
        b.putShort((short) blockAlign);
        b.putShort((short) bitsPerSample);
        putAscii(b, "data");
        b.putInt(dataBytes);
        return b.array();
    }

    /** Writes a complete 16 kHz mono segment file. */
    static void write(File file, short[] pcm, int offset, int length) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(header(SAMPLE_RATE, CHANNELS, BITS, length * 2));
            writeSamples(out, pcm, offset, length);
        }
    }

    /** Writes PCM16LE samples to an already-open stream (header must precede). */
    static void writeSamples(OutputStream out, short[] pcm, int offset, int length)
            throws IOException {
        byte[] chunk = new byte[8192];
        int used = 0;
        int end = offset + length;
        for (int i = offset; i < end; i++) {
            short v = pcm[i];
            chunk[used++] = (byte) (v & 0xff);
            chunk[used++] = (byte) ((v >> 8) & 0xff);
            if (used == chunk.length) {
                out.write(chunk, 0, used);
                used = 0;
            }
        }
        if (used > 0) out.write(chunk, 0, used);
    }

    private static void putAscii(ByteBuffer b, String s) {
        b.put(s.getBytes(StandardCharsets.US_ASCII));
    }
}
