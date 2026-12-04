package ai.onezion.phoneclip;

/**
 * Pure drive loop of the synchronous AAC encoder (no android.*), so its
 * give-up rules are host-testable. {@link AacChunkEncoder} supplies the
 * MediaCodec + MediaMuxer side through {@link Codec}.
 *
 * Give-up rules:
 *  - no progress for {@code timeoutMs}, measured over the whole loop (input
 *    and output phases): progress is any accepted input buffer, any output
 *    buffer, or the output format change;
 *  - the thread is interrupted (job cancelled); the interrupt flag is kept
 *    for the caller;
 *  - any exception from the codec.
 * Whatever the outcome, {@link Codec#release()} runs exactly once, and the
 * caller falls back to WAV for the chunk when this returns false.
 */
final class AacEncodeLoop {
    static final int TRY_AGAIN = -1;
    static final int FORMAT_CHANGED = -2;
    static final int INPUT_SAMPLES = 4096;
    static final long NO_PROGRESS_TIMEOUT_MS = 20_000;
    private static final long DEQUEUE_TIMEOUT_US = 10_000;

    /** The codec + muxer pair, as seen by the loop. */
    interface Codec {
        /** Input buffer index, or a negative value when none is free yet. */
        int dequeueInput(long timeoutUs) throws Exception;

        /** Queues up to {@code count} samples; returns how many were taken (0 = unusable). */
        int queueInput(int index, short[] pcm, int offset, int count, long ptsUs)
                throws Exception;

        void queueEndOfStream(int index, long ptsUs) throws Exception;

        /** Output buffer index, {@link #FORMAT_CHANGED}, or another negative value. */
        int dequeueOutput(long timeoutUs) throws Exception;

        /** Adds the track and starts the muxer; false when the format changes twice. */
        boolean outputFormatChanged() throws Exception;

        /** Writes and releases one output buffer; true at end of stream. */
        boolean writeOutput(int index) throws Exception;

        /** Stops the muxer; true when a non-empty file was produced. */
        boolean finish() throws Exception;

        /** Releases codec and muxer; must not throw. */
        void release();
    }

    interface Clock {
        long nowMs();
    }

    private AacEncodeLoop() {}

    static boolean encode(Codec codec, short[] pcm, int offset, int length, long timeoutMs,
                          Clock clock) {
        try {
            return run(codec, pcm, offset, length, timeoutMs, clock) && codec.finish();
        } catch (Throwable t) {
            return false;
        } finally {
            codec.release();
        }
    }

    private static boolean run(Codec codec, short[] pcm, int offset, int length,
                               long timeoutMs, Clock clock) throws Exception {
        int fed = 0;
        boolean inputDone = false;
        boolean outputDone = false;
        long lastProgress = clock.nowMs();
        while (!outputDone) {
            if (Thread.currentThread().isInterrupted()) return false;
            if (!inputDone) {
                int in = codec.dequeueInput(DEQUEUE_TIMEOUT_US);
                if (in >= 0) {
                    lastProgress = clock.nowMs();
                    int n = Math.min(length - fed, INPUT_SAMPLES);
                    if (n <= 0) {
                        codec.queueEndOfStream(in, pts(fed));
                        inputDone = true;
                    } else {
                        int used = codec.queueInput(in, pcm, offset + fed, n, pts(fed));
                        if (used <= 0) return false;
                        fed += used;
                    }
                }
            }
            int out = codec.dequeueOutput(DEQUEUE_TIMEOUT_US);
            if (out == FORMAT_CHANGED) {
                if (!codec.outputFormatChanged()) return false;
                lastProgress = clock.nowMs();
            } else if (out >= 0) {
                lastProgress = clock.nowMs();
                if (codec.writeOutput(out)) outputDone = true;
            }
            if (!outputDone && clock.nowMs() - lastProgress > timeoutMs) return false;
        }
        return true;
    }

    private static long pts(int samples) {
        return samples * 1_000_000L / AudioSegmenter.SAMPLE_RATE;
    }
}
