package ai.onezion.phoneclip;

import java.util.Arrays;

/**
 * Splits 16 kHz mono PCM16 into contiguous chunks, cutting at the quietest
 * 100 ms frame so a provider never gets a cut through the middle of a word.
 *
 * Plans (binding):
 *  - {@link #MULTIPART} (mac-relay, transcriptions; Groq free tier): first
 *    chunk target 30 s, legal cut window [20 s, 45 s]; later chunks target
 *    300 s, window [240 s, 360 s];
 *  - {@link #CHAT_AUDIO}: every chunk target 60 s, window [50 s, 90 s] (the
 *    original plan; base64 WAV in a JSON body stays small).
 *
 * A cut is the centre of the lowest-RMS 100 ms frame in the window; ties
 * (digital silence has RMS 0 everywhere) go to the frame nearest the target.
 *
 * Tail rule: no chunk after a cut is shorter than {@link #TAIL_MIN_MS}. The
 * decision is taken once max + 2 s is buffered (so a cut at most at max
 * always leaves at least 2 s behind it), and the EOF cut window ends 2 s
 * before EOF; when no frame fits, the remainder is merged into the chunk
 * instead of becoming a sub-second request.
 *
 * Structural chunk-count bound for a source of D ms (see {@link #maxChunks}):
 * every non-final chunk is at least its window minimum, and a final chunk
 * after a cut is at least 2 s, so N <= 2 + floor((D - firstMin - 2 s) / laterMin)
 * once D >= firstMin + 2 s, else N = 1. For one hour on the multipart plan
 * that is 16; a loudness ramp that forces every cut to the window start
 * reaches it.
 *
 * Pure Java: no android.*, no org.json. The caller streams PCM in; this class
 * holds at most one chunk maximum plus 2.1 s in memory (never the file).
 */
final class AudioSegmenter {
    static final int SAMPLE_RATE = 16000;
    static final int FRAME_MS = 100;
    static final int FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000; // 1600
    static final int TAIL_MIN_MS = 2000;
    private static final int TAIL_SAMPLES = TAIL_MIN_MS * SAMPLE_RATE / 1000;

    static final class Plan {
        final int firstMinMs;
        final int firstTargetMs;
        final int firstMaxMs;
        final int laterMinMs;
        final int laterTargetMs;
        final int laterMaxMs;

        Plan(int firstMinMs, int firstTargetMs, int firstMaxMs,
             int laterMinMs, int laterTargetMs, int laterMaxMs) {
            this.firstMinMs = firstMinMs;
            this.firstTargetMs = firstTargetMs;
            this.firstMaxMs = firstMaxMs;
            this.laterMinMs = laterMinMs;
            this.laterTargetMs = laterTargetMs;
            this.laterMaxMs = laterMaxMs;
        }
    }

    static final Plan MULTIPART = new Plan(20000, 30000, 45000, 240000, 300000, 360000);
    static final Plan CHAT_AUDIO = new Plan(50000, 60000, 90000, 50000, 60000, 90000);

    static final int FIRST_MIN_MS = MULTIPART.firstMinMs;
    static final int FIRST_TARGET_MS = MULTIPART.firstTargetMs;
    static final int FIRST_MAX_MS = MULTIPART.firstMaxMs;
    static final int LATER_MIN_MS = MULTIPART.laterMinMs;
    static final int LATER_TARGET_MS = MULTIPART.laterTargetMs;
    static final int LATER_MAX_MS = MULTIPART.laterMaxMs;

    static Plan planFor(String mode) {
        return TranscribeRequest.MODE_CHAT_AUDIO.equals(mode) ? CHAT_AUDIO : MULTIPART;
    }

    /** Upper bound on the number of chunks for a source of {@code durationMs}. */
    static int maxChunks(long durationMs, Plan plan) {
        if (durationMs <= 0) return 0;
        long splitAt = (long) plan.firstMinMs + TAIL_MIN_MS;
        if (durationMs < splitAt) return 1;
        return (int) (2 + (durationMs - splitAt) / plan.laterMinMs);
    }

    /** Receives one contiguous segment; the array is only valid during the call. */
    interface Sink {
        void onSegment(long startSample, short[] samples, int offset, int length);
    }

    private final Plan plan;
    private final Sink sink;
    private short[] buf;
    private int size;
    private long consumed;
    private boolean emittedAny;
    private boolean finished;

    AudioSegmenter(Sink sink) {
        this(MULTIPART, sink);
    }

    AudioSegmenter(Plan plan, Sink sink) {
        if (plan == null) throw new IllegalArgumentException("plan");
        if (sink == null) throw new IllegalArgumentException("sink");
        this.plan = plan;
        this.sink = sink;
        this.buf = new short[samples(plan.firstMaxMs) + TAIL_SAMPLES + FRAME_SAMPLES];
    }

    void feed(short[] samples, int offset, int length) {
        if (finished) throw new IllegalStateException("segmenter already finished");
        if (length <= 0) return;
        int pos = offset;
        int end = offset + length;
        while (pos < end) {
            int decide = maxSamples() + TAIL_SAMPLES;
            int room = decide - size;
            if (room <= 0) {
                emitOne();
                continue;
            }
            int take = Math.min(room, end - pos);
            ensure(size + take);
            System.arraycopy(samples, pos, buf, size, take);
            size += take;
            pos += take;
            if (size >= decide) emitOne();
        }
    }

    /**
     * EOF decision: with at least the current minimum buffered, cut at the
     * quietest frame in [min, min(max, buffered - 2 s)] and keep the remainder
     * as the last chunk. When no frame fits there (a file shorter than its
     * minimum, or a remainder that would be under 2 s), everything buffered is
     * one chunk; that chunk is still within max because the decision point
     * leaves less than max + 2 s here and min + 2.1 s <= max for both plans.
     */
    void finish() {
        if (finished) return;
        finished = true;
        if (size <= 0) return;
        int min = minSamples();
        if (size >= min) {
            int limit = Math.min(maxSamples(), size - TAIL_SAMPLES);
            int cut = chooseCut(limit, min, targetSamples());
            if (cut > 0 && cut < size) emit(cut);
        }
        if (size > 0) emit(size);
    }

    /** Mid-stream decision: max + 2 s is buffered, cut at most at max. */
    private void emitOne() {
        int max = maxSamples();
        int cut = chooseCut(max, minSamples(), targetSamples());
        emit(cut > 0 ? cut : max);
    }

    /**
     * Centre of the lowest-RMS full 100 ms frame in [min, limit], ties to the
     * frame nearest the target; -1 when no full frame fits.
     */
    private int chooseCut(int limitSamples, int minSamples, int targetSamples) {
        int firstStart = ceilToFrame(minSamples);
        int lastStart = ((limitSamples - FRAME_SAMPLES) / FRAME_SAMPLES) * FRAME_SAMPLES;
        int bestStart = -1;
        double bestRms = Double.MAX_VALUE;
        long bestDistance = Long.MAX_VALUE;
        for (int start = firstStart; start <= lastStart; start += FRAME_SAMPLES) {
            double rms = rms(buf, start, FRAME_SAMPLES);
            long centre = start + FRAME_SAMPLES / 2;
            long distance = Math.abs(centre - (long) targetSamples);
            if (rms < bestRms - 1e-9
                    || (Math.abs(rms - bestRms) <= 1e-9 && distance < bestDistance)) {
                bestRms = rms;
                bestDistance = distance;
                bestStart = start;
            }
        }
        if (bestStart < 0) return -1;
        return bestStart + FRAME_SAMPLES / 2;
    }

    private void emit(int count) {
        if (count <= 0) return;
        long start = consumed;
        sink.onSegment(start, buf, 0, count);
        int left = size - count;
        if (left > 0) System.arraycopy(buf, count, buf, 0, left);
        size = left;
        consumed += count;
        emittedAny = true;
    }

    private int minSamples() {
        return samples(emittedAny ? plan.laterMinMs : plan.firstMinMs);
    }

    private int targetSamples() {
        return samples(emittedAny ? plan.laterTargetMs : plan.firstTargetMs);
    }

    private int maxSamples() {
        return samples(emittedAny ? plan.laterMaxMs : plan.firstMaxMs);
    }

    private static int samples(int ms) {
        return (int) ((long) ms * SAMPLE_RATE / 1000L);
    }

    private void ensure(int need) {
        if (need > buf.length) {
            buf = Arrays.copyOf(buf, Math.max(need, buf.length * 2));
        }
    }

    private static int ceilToFrame(int sample) {
        return ((sample + FRAME_SAMPLES - 1) / FRAME_SAMPLES) * FRAME_SAMPLES;
    }

    private static double rms(short[] data, int offset, int length) {
        double sum = 0;
        for (int i = offset; i < offset + length; i++) {
            double v = data[i];
            sum += v * v;
        }
        return Math.sqrt(sum / length);
    }
}
