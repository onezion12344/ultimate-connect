package ai.onezion.phoneclip;

import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Host-only tests for the fast-transcription pure core: segmenter, WAV writer,
 * merge/format logic, the streamed request builders and their HTTP senders,
 * the encoder loop policy and the job segment state machine.
 *
 * No Android runtime, no Gradle. The only network use is a loopback
 * HttpServer started by this test.
 */
public final class FastTranscribeTest {
    private static int passed;
    private static int failed;

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("PASS  " + name);
        } else {
            failed++;
            System.out.println("FAIL  " + name);
        }
    }

    private static void checkEq(String name, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (!ok) {
            System.out.println("      expected=" + expected + " actual=" + actual);
        }
        check(name, ok);
    }

    // ---- signal helpers ----------------------------------------------------

    private static short[] tone(int seconds, int sampleRate) {
        int n = seconds * sampleRate;
        short[] out = new short[n];
        for (int i = 0; i < n; i++) {
            double t = i / (double) sampleRate;
            double env = 0.20 + 0.15 * Math.sin(2 * Math.PI * 0.05 * t);
            out[i] = (short) Math.round(env * 12000 * Math.sin(2 * Math.PI * 220 * t));
        }
        return out;
    }

    private static short[] toneMs(int ms, int sampleRate) {
        int n = (int) ((long) ms * sampleRate / 1000);
        short[] full = tone(ms / 1000 + 1, sampleRate);
        return Arrays.copyOf(full, n);
    }

    private static void feedAll(AudioSegmenter segmenter, short[] pcm, int chunk) {
        for (int off = 0; off < pcm.length; off += chunk) {
            int n = Math.min(chunk, pcm.length - off);
            segmenter.feed(pcm, off, n);
        }
    }

    private static final class Collect implements AudioSegmenter.Sink {
        final List<long[]> ranges = new ArrayList<>();
        final List<short[]> data = new ArrayList<>();

        @Override public void onSegment(long startSample, short[] samples, int offset, int length) {
            ranges.add(new long[] { startSample, startSample + length });
            data.add(Arrays.copyOfRange(samples, offset, offset + length));
        }
    }

    /** Keeps only ranges: the 1 h case must not retain an hour of PCM. */
    private static final class RangeCollect implements AudioSegmenter.Sink {
        final List<long[]> ranges = new ArrayList<>();

        @Override public void onSegment(long startSample, short[] samples, int offset, int length) {
            ranges.add(new long[] { startSample, startSample + length });
        }
    }

    private static void feedToneStreaming(AudioSegmenter s, int seconds, int rate) {
        short[] buf = new short[4096];
        long total = (long) seconds * rate;
        long done = 0;
        while (done < total) {
            int n = (int) Math.min(buf.length, total - done);
            for (int i = 0; i < n; i++) {
                long k = done + i;
                double t = k / (double) rate;
                double env = 0.20 + 0.15 * Math.sin(2 * Math.PI * 0.05 * t);
                buf[i] = (short) Math.round(env * 12000 * Math.sin(2 * Math.PI * 220 * t));
            }
            s.feed(buf, 0, n);
            done += n;
        }
    }

    /**
     * Adversarial signal: loudness strictly increases with time, so the
     * quietest frame of every legal window is its first frame and every cut
     * lands at the earliest legal point. This produces the most chunks the
     * segmenter can ever emit for a given duration.
     */
    private static void feedRampStreaming(AudioSegmenter s, int seconds, int rate) {
        short[] buf = new short[4096];
        long total = (long) seconds * rate;
        long done = 0;
        while (done < total) {
            int n = (int) Math.min(buf.length, total - done);
            for (int i = 0; i < n; i++) {
                long k = done + i;
                long amp = Math.min(32767, 1 + k / 1758);
                buf[i] = (short) ((k & 1) == 0 ? amp : -amp);
            }
            s.feed(buf, 0, n);
            done += n;
        }
    }

    private static long ms(long samples) {
        return samples * 1000L / AudioSegmenter.SAMPLE_RATE;
    }

    // ---- segmenter ---------------------------------------------------------

    private static void segmenterHourIsBoundedAndContiguous() {
        int rate = AudioSegmenter.SAMPLE_RATE;
        RangeCollect c = new RangeCollect();
        AudioSegmenter s = new AudioSegmenter(c);
        feedToneStreaming(s, 3600, rate);
        s.finish();

        int bound = AudioSegmenter.maxChunks(3600_000L, AudioSegmenter.MULTIPART);
        check("segmenter: 1 h tone stays within the structural bound ("
                + c.ranges.size() + " <= " + bound + ")", c.ranges.size() <= bound);
        boolean bounded = true;
        boolean contiguous = true;
        long prevEnd = -1;
        long samples = 0;
        for (int i = 0; i < c.ranges.size(); i++) {
            long[] r = c.ranges.get(i);
            long maxMs = i == 0 ? AudioSegmenter.FIRST_MAX_MS : AudioSegmenter.LATER_MAX_MS;
            if (r[1] - r[0] > maxMs * (long) rate / 1000) bounded = false;
            if (prevEnd >= 0 && r[0] != prevEnd) contiguous = false;
            prevEnd = r[1];
            samples += r[1] - r[0];
        }
        check("segmenter: no chunk exceeds its 45 s / 360 s ceiling", bounded);
        check("segmenter: chunks are contiguous with no gap or overlap", contiguous);
        checkEq("segmenter: every sample is kept exactly once",
                (long) 3600 * rate, samples);
        checkEq("segmenter: last chunk ends at EOF", (long) 3600 * rate, prevEnd);
    }

    /**
     * The structural bound: every non-final chunk is at least its plan's
     * minimum (first 20 s, later 240 s) and a final chunk after a cut is at
     * least the 2 s tail, so N <= 2 + floor((D - 20 s - 2 s) / 240 s).
     * The ramp makes every cut land at the earliest legal frame, so it must
     * reach the bound exactly.
     */
    private static void segmenterStructuralBound() {
        int rate = AudioSegmenter.SAMPLE_RATE;
        checkEq("bound: 1 h multipart bound is 16 chunks", 16,
                AudioSegmenter.maxChunks(3600_000L, AudioSegmenter.MULTIPART));
        checkEq("bound: a 15 s file is one chunk", 1,
                AudioSegmenter.maxChunks(15_000L, AudioSegmenter.MULTIPART));
        checkEq("bound: 21 s cannot split (first >= 20 s, tail >= 2 s)", 1,
                AudioSegmenter.maxChunks(21_000L, AudioSegmenter.MULTIPART));
        checkEq("bound: 10 min chat-audio bound is 12 chunks", 12,
                AudioSegmenter.maxChunks(600_000L, AudioSegmenter.CHAT_AUDIO));
        checkEq("bound: empty input has no chunk", 0,
                AudioSegmenter.maxChunks(0L, AudioSegmenter.MULTIPART));

        RangeCollect c = new RangeCollect();
        AudioSegmenter s = new AudioSegmenter(AudioSegmenter.MULTIPART, c);
        feedRampStreaming(s, 3600, rate);
        s.finish();
        checkEq("bound: 1 h worst-case ramp reaches exactly the bound", 16, c.ranges.size());
        checkEq("bound: worst-case first chunk is cut at 20.05 s", 20050L,
                ms(c.ranges.get(0)[1] - c.ranges.get(0)[0]));
        boolean laterAtMin = true;
        for (int i = 1; i < c.ranges.size() - 1; i++) {
            long len = c.ranges.get(i)[1] - c.ranges.get(i)[0];
            if (ms(len) != 240050L) laterAtMin = false;
        }
        check("bound: worst-case later chunks are cut at 240.05 s", laterAtMin);
        long last = c.ranges.get(c.ranges.size() - 1)[1] - c.ranges.get(c.ranges.size() - 1)[0];
        checkEq("bound: worst-case remainder is the 219.25 s last chunk", 219250L, ms(last));

        RangeCollect chat = new RangeCollect();
        AudioSegmenter cs = new AudioSegmenter(AudioSegmenter.CHAT_AUDIO, chat);
        feedRampStreaming(cs, 600, rate);
        cs.finish();
        checkEq("bound: 10 min chat-audio ramp reaches exactly its bound", 12,
                chat.ranges.size());

        int[] durations = { 25, 47, 61, 299, 601, 1234 };
        boolean within = true;
        for (int d : durations) {
            RangeCollect t = new RangeCollect();
            AudioSegmenter ts = new AudioSegmenter(AudioSegmenter.MULTIPART, t);
            feedToneStreaming(ts, d, rate);
            ts.finish();
            if (t.ranges.size() > AudioSegmenter.maxChunks(d * 1000L,
                    AudioSegmenter.MULTIPART)) {
                within = false;
                System.out.println("      " + d + " s -> " + t.ranges.size() + " chunks");
            }
        }
        check("bound: tone files of several lengths stay within the bound", within);
    }

    private static void segmenterFirstCutWindow() {
        int rate = AudioSegmenter.SAMPLE_RATE;
        short[] pcm = tone(60, rate);
        Arrays.fill(pcm, 25 * rate, 25 * rate + 3 * (rate / 10), (short) 0);
        Collect c = new Collect();
        AudioSegmenter s = new AudioSegmenter(c);
        feedAll(s, pcm, rate / 10);
        s.finish();

        long cutMs = c.ranges.get(0)[1] * 1000L / rate;
        check("segmenter: first cut lands inside a 25 s silence (got " + cutMs + " ms)",
                cutMs > 25000 && cutMs < 25300);
        check("segmenter: first chunk never exceeds 45 s", cutMs <= 45000);
    }

    private static void segmenterLaterCutWindow() {
        int rate = AudioSegmenter.SAMPLE_RATE;
        short[] pcm = tone(330, rate);
        Arrays.fill(pcm, 30 * rate, 30 * rate + 3 * (rate / 10), (short) 0);
        Arrays.fill(pcm, 280 * rate, 280 * rate + 3 * (rate / 10), (short) 0);
        Collect c = new Collect();
        AudioSegmenter s = new AudioSegmenter(c);
        feedAll(s, pcm, rate / 10);
        s.finish();

        check("segmenter: a later silence creates a second chunk", c.ranges.size() >= 3);
        long secondCutMs = c.ranges.get(1)[1] * 1000L / rate;
        check("segmenter: later cut lands inside a 280 s silence (got " + secondCutMs + " ms)",
                secondCutMs > 280000 && secondCutMs < 280300);
        long laterLength = (c.ranges.get(1)[1] - c.ranges.get(1)[0]) * 1000L / rate;
        check("segmenter: later chunk is within the 240-360 s window",
                laterLength >= 240000 && laterLength <= 360000);
    }

    private static void segmenterShortInputIsOneSegment() {
        int rate = AudioSegmenter.SAMPLE_RATE;
        short[] pcm = tone(15, rate);
        Collect c = new Collect();
        AudioSegmenter s = new AudioSegmenter(c);
        feedAll(s, pcm, 1234);
        s.finish();
        checkEq("segmenter: 15 s input is exactly one segment", 1, c.ranges.size());
        checkEq("segmenter: 15 s segment starts at 0", 0L, c.ranges.get(0)[0]);
        checkEq("segmenter: 15 s segment ends at 15 s", 15L * rate, c.ranges.get(0)[1]);
    }

    private static void segmenterExactMillisecondsAndRemainder() {
        int rate = AudioSegmenter.SAMPLE_RATE;
        short[] pcm = tone(61, rate);
        Collect c = new Collect();
        AudioSegmenter s = new AudioSegmenter(c);
        feedAll(s, pcm, 777);
        s.finish();

        boolean exact = true;
        for (long[] r : c.ranges) {
            if (r[0] * 1000L / rate * 16 != r[0]
                    || r[1] * 1000L / rate * 16 != r[1]) {
                exact = false;
            }
        }
        check("segmenter: boundaries derive exactly from sample counts", exact);
        checkEq("segmenter: EOF remainder is its own last segment",
                (long) pcm.length, c.ranges.get(c.ranges.size() - 1)[1]);
        long total = 0;
        for (long[] r : c.ranges) total += r[1] - r[0];
        checkEq("segmenter: 61 s input keeps all samples", (long) pcm.length, total);
        check("segmenter: 61 s input yields more than one segment", c.ranges.size() > 1);
    }

    private static boolean noShortTail(List<long[]> ranges) {
        if (ranges.size() < 2) return true;
        for (long[] r : ranges) {
            if (ms(r[1] - r[0]) < AudioSegmenter.TAIL_MIN_MS) return false;
        }
        return true;
    }

    private static String lengths(List<long[]> ranges) {
        StringBuilder b = new StringBuilder();
        for (long[] r : ranges) {
            if (b.length() > 0) b.append(" + ");
            b.append(ms(r[1] - r[0])).append(" ms");
        }
        return b.toString();
    }

    /** A remainder under 2 s is merged instead of becoming its own request. */
    private static void segmenterMergesShortTail() {
        int rate = AudioSegmenter.SAMPLE_RATE;
        checkEq("tail: the merge threshold is 2 s", 2000, AudioSegmenter.TAIL_MIN_MS);

        Collect a = new Collect();
        AudioSegmenter sa = new AudioSegmenter(a);
        feedAll(sa, toneMs(20500, rate), 999);
        sa.finish();
        checkEq("tail: 20.5 s is one chunk, not 20 s + a sub-second tail ("
                + lengths(a.ranges) + ")", 1, a.ranges.size());

        // Quiet frame right before the 45 s decision point: the old segmenter
        // cut at 44.95 s mid-stream and left a 1.05 s tail at EOF.
        short[] b = toneMs(46000, rate);
        Arrays.fill(b, 44900 * rate / 1000, 45000 * rate / 1000, (short) 0);
        Collect cb = new Collect();
        AudioSegmenter sb = new AudioSegmenter(cb);
        feedAll(sb, b, rate / 10);
        sb.finish();
        check("tail: a cut made before EOF never leaves a tail under 2 s ("
                + lengths(cb.ranges) + ")", noShortTail(cb.ranges));

        // Quiet end at EOF (review R4): 300 ms of silence holds at least two
        // full analysis frames whatever the frame alignment, so the old
        // segmenter cut there and emitted a sub-second last chunk.
        short[] c = tone(300, rate);
        Arrays.fill(c, c.length - 3 * rate / 10, c.length, (short) 0);
        Collect cc = new Collect();
        AudioSegmenter sc = new AudioSegmenter(cc);
        feedAll(sc, c, 4096);
        sc.finish();
        check("tail: a quiet last frame is not cut off as its own chunk ("
                + lengths(cc.ranges) + ")", noShortTail(cc.ranges));
        long total = 0;
        for (long[] r : cc.ranges) total += r[1] - r[0];
        checkEq("tail: merging keeps every sample", (long) c.length, total);
        boolean ceiling = true;
        for (int i = 0; i < cc.ranges.size(); i++) {
            long max = i == 0 ? AudioSegmenter.FIRST_MAX_MS : AudioSegmenter.LATER_MAX_MS;
            if (ms(cc.ranges.get(i)[1] - cc.ranges.get(i)[0]) > max) ceiling = false;
        }
        check("tail: merging never exceeds the chunk ceiling", ceiling);
    }

    /** chat-audio keeps the original plan: target 60 s, window [50 s, 90 s]. */
    private static void segmenterChatAudioPlan() {
        int rate = AudioSegmenter.SAMPLE_RATE;
        check("plan: chat-audio mode uses the 60 s plan",
                AudioSegmenter.planFor(TranscribeRequest.MODE_CHAT_AUDIO)
                        == AudioSegmenter.CHAT_AUDIO);
        check("plan: mac-relay uses the multipart plan",
                AudioSegmenter.planFor(TranscribeRequest.MODE_MAC_RELAY)
                        == AudioSegmenter.MULTIPART);
        check("plan: transcriptions uses the multipart plan",
                AudioSegmenter.planFor(TranscribeRequest.MODE_TRANSCRIPTIONS)
                        == AudioSegmenter.MULTIPART);
        check("plan: an unknown/legacy mode uses the multipart plan",
                AudioSegmenter.planFor(null) == AudioSegmenter.MULTIPART);
        checkEq("plan: chat-audio target is 60 s", 60000,
                AudioSegmenter.CHAT_AUDIO.laterTargetMs);
        checkEq("plan: chat-audio max is 90 s", 90000,
                AudioSegmenter.CHAT_AUDIO.laterMaxMs);
        checkEq("plan: chat-audio first max is 90 s", 90000,
                AudioSegmenter.CHAT_AUDIO.firstMaxMs);

        RangeCollect c = new RangeCollect();
        AudioSegmenter s = new AudioSegmenter(AudioSegmenter.CHAT_AUDIO, c);
        feedToneStreaming(s, 400, rate);
        s.finish();
        boolean window = true;
        for (int i = 0; i < c.ranges.size(); i++) {
            long len = ms(c.ranges.get(i)[1] - c.ranges.get(i)[0]);
            boolean last = i == c.ranges.size() - 1;
            if (len > 90000 || (!last && len < 50000)) window = false;
        }
        check("plan: chat-audio chunks stay in [50 s, 90 s] (" + lengths(c.ranges) + ")",
                window);
        check("plan: chat-audio 400 s is more than four chunks", c.ranges.size() > 4);
    }

    // ---- chunk files / source policy / 429 ---------------------------------

    private static void chunkFileSelection() {
        checkEq("chunk: AAC name", "chunk-0003.m4a", ChunkFile.name(3, true));
        checkEq("chunk: WAV name", "chunk-0003.wav", ChunkFile.name(3, false));
        checkEq("chunk: AAC MIME", "audio/mp4",
                ChunkFile.mimeOf(new File("chunk-0003.m4a")));
        checkEq("chunk: WAV MIME", "audio/wav",
                ChunkFile.mimeOf(new File("chunk-0003.wav")));
        check("chunk: relay uses AAC for a later chunk when the encoder succeeded",
                ChunkFile.useAac(TranscribeRequest.MODE_MAC_RELAY, 1, true));
        check("chunk: encoder failure falls back to WAV",
                !ChunkFile.useAac(TranscribeRequest.MODE_MAC_RELAY, 1, false));
        check("chunk: chat-audio stays WAV because input_audio has no m4a",
                !ChunkFile.useAac(TranscribeRequest.MODE_CHAT_AUDIO, 1, true));
    }

    /** First text fast: chunk 0 skips the AAC encode and goes up as WAV. */
    private static void firstChunkSkipsEncode() {
        check("latency: relay chunk 0 is not encoded",
                !ChunkFile.tryAac(TranscribeRequest.MODE_MAC_RELAY, 0));
        check("latency: direct transcriptions chunk 0 is not encoded",
                !ChunkFile.tryAac(TranscribeRequest.MODE_TRANSCRIPTIONS, 0));
        check("latency: relay chunk 1 is encoded",
                ChunkFile.tryAac(TranscribeRequest.MODE_MAC_RELAY, 1));
        check("latency: direct transcriptions chunk 7 is encoded",
                ChunkFile.tryAac(TranscribeRequest.MODE_TRANSCRIPTIONS, 7));
        check("latency: chat-audio never encodes",
                !ChunkFile.tryAac(TranscribeRequest.MODE_CHAT_AUDIO, 3));
        check("latency: chunk 0 stays WAV even if an encoder result were passed",
                !ChunkFile.useAac(TranscribeRequest.MODE_MAC_RELAY, 0, true));
    }

    private static void sourcePolicy() {
        check("source: a content URI from another app is allowed",
                SourcePolicy.allowed("content", "com.example.provider",
                        SourcePolicy.OWN_AUTHORITY));
        check("source: file:// is rejected",
                !SourcePolicy.allowed("file", null, SourcePolicy.OWN_AUTHORITY));
        check("source: our own provider authority is rejected",
                !SourcePolicy.allowed("content", SourcePolicy.OWN_AUTHORITY,
                        SourcePolicy.OWN_AUTHORITY));
        check("source: a missing scheme is rejected",
                !SourcePolicy.allowed(null, "com.example.provider",
                        SourcePolicy.OWN_AUTHORITY));
        check("source: CONTENT is case-insensitive",
                SourcePolicy.allowed("CONTENT", "com.example.provider",
                        SourcePolicy.OWN_AUTHORITY));
    }

    private static void retryAfterParsing() {
        checkEq("retry: Retry-After seconds",
                7000L, RetryAfter.delayMs(java.util.Map.of("Retry-After", "7")));
        checkEq("retry: header names are case-insensitive",
                5000L, RetryAfter.delayMs(java.util.Map.of("retry-after", "5")));
        checkEq("retry: default is 10 s",
                10000L, RetryAfter.delayMs(java.util.Collections.emptyMap()));
        checkEq("retry: below the 2 s floor is clamped",
                2000L, RetryAfter.delayMs(java.util.Map.of("Retry-After", "0")));
        checkEq("retry: above the 60 s ceiling is clamped",
                60000L, RetryAfter.delayMs(java.util.Map.of("Retry-After", "120")));
        checkEq("retry: Retry-After wins over the reset header",
                7000L, RetryAfter.delayMs(java.util.Map.of(
                        "Retry-After", "7",
                        "x-ratelimit-reset-requests", "30s")));
        checkEq("retry: parses 2.5s", 2500L, RetryAfter.parseDuration("2.5s"));
        checkEq("retry: parses 1m3s", 63000L, RetryAfter.parseDuration("1m3s"));
        checkEq("retry: parses 1h2m3s", 3723000L,
                RetryAfter.parseDuration("1h2m3s"));
        checkEq("retry: rejects a non-duration", -1L, RetryAfter.parseDuration("soon"));
    }

    private static void retryBudget() {
        RetryAfter.Budget budget = new RetryAfter.Budget();
        boolean allAllowed = true;
        for (int i = 0; i < 10; i++) {
            if (!budget.allow(60000)) allAllowed = false;
        }
        check("retry: ten 60 s waits fit the 10 min cap", allAllowed);
        check("retry: the next wait would exceed the cap", !budget.allow(60000));
        checkEq("retry: waited total is tracked", 600000L, budget.waitedMs());

        RetryAfter.Budget fresh = new RetryAfter.Budget();
        check("retry: a single wait over the cap is refused", !fresh.allow(600001));
    }

    // ---- WAV writer --------------------------------------------------------

    private static void wavHeader() {
        int dataBytes = 32000;
        byte[] h = WavWriter.header(16000, 1, 16, dataBytes);
        checkEq("wav: header is 44 bytes", 44, h.length);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        checkEq("wav: RIFF magic", "RIFF", new String(h, 0, 4, StandardCharsets.US_ASCII));
        checkEq("wav: RIFF chunk size", 36 + dataBytes, b.getInt(4));
        checkEq("wav: WAVE tag", "WAVE", new String(h, 8, 4, StandardCharsets.US_ASCII));
        checkEq("wav: fmt chunk", "fmt ", new String(h, 12, 4, StandardCharsets.US_ASCII));
        checkEq("wav: fmt chunk size", 16, b.getInt(16));
        checkEq("wav: PCM format", (short) 1, b.getShort(20));
        checkEq("wav: mono", (short) 1, b.getShort(22));
        checkEq("wav: 16 kHz", 16000, b.getInt(24));
        checkEq("wav: byte rate", 32000, b.getInt(28));
        checkEq("wav: block align", (short) 2, b.getShort(32));
        checkEq("wav: 16-bit", (short) 16, b.getShort(34));
        checkEq("wav: data chunk", "data", new String(h, 36, 4, StandardCharsets.US_ASCII));
        checkEq("wav: data size", dataBytes, b.getInt(40));
    }

    private static void wavFile() throws Exception {
        short[] pcm = new short[] { 1, -2, 300, -400 };
        File f = File.createTempFile("wavtest", ".wav");
        try {
            WavWriter.write(f, pcm, 0, pcm.length);
            byte[] all = Files.readAllBytes(f.toPath());
            checkEq("wav: file length is header plus PCM16", 44 + pcm.length * 2, all.length);
            ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
            checkEq("wav: file data size field", pcm.length * 2, b.getInt(40));
            checkEq("wav: first sample round-trips", (short) 1, b.getShort(44));
            checkEq("wav: negative sample round-trips", (short) -400,
                    b.getShort(44 + 3 * 2));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    // ---- merge / format ----------------------------------------------------

    private static TranscriptFormat.Segment seg(int i, long start, long end,
                                                String status, String text) {
        return new TranscriptFormat.Segment(i, start, end, status, text);
    }

    private static void mergeOrdersOutOfOrderSegments() {
        List<TranscriptFormat.Segment> list = new ArrayList<>();
        list.add(seg(2, 115000, 175000, "done", "第三段"));
        list.add(seg(0, 0, 55000, "done", "第一段"));
        list.add(seg(1, 55000, 115000, "done", "第二段"));

        checkEq("merge: plain text is ordered with stamps",
                "[00:00] 第一段\n[00:55] 第二段\n[01:55] 第三段",
                TranscriptFormat.plainText(list));
        checkEq("merge: >=1 h uses h:mm:ss",
                "1:02:03", TranscriptFormat.stamp(3723000));
        checkEq("merge: sub-hour stays mm:ss", "01:55", TranscriptFormat.stamp(115000));
    }

    private static void mergeFlagsPartialFailure() {
        List<TranscriptFormat.Segment> list = new ArrayList<>();
        list.add(seg(2, 115000, 175000, "done", "第三段"));
        list.add(seg(0, 0, 55000, "done", "第一段"));
        list.add(seg(1, 55000, 115000, "failed", null));

        String annotated = TranscriptFormat.annotatedText(list);
        check("merge: failed segment is flagged in the live text",
                annotated.contains("00:55") && annotated.contains("转写失败"));
        check("merge: done segments keep their stamps and order",
                annotated.indexOf("[00:00] 第一段") >= 0
                        && annotated.indexOf("[00:00]") < annotated.indexOf("00:55")
                        && annotated.indexOf("[01:55] 第三段") > annotated.indexOf("00:55"));
        checkEq("merge: partial status when some segments failed",
                "partial", TranscriptFormat.statusFor(2, 1, 0, true));
        checkEq("merge: all failed is failed",
                "failed", TranscriptFormat.statusFor(0, 2, 0, true));
        checkEq("merge: pending work is still running",
                "running", TranscriptFormat.statusFor(2, 0, 1, true));
        checkEq("merge: decode not finished is running",
                "running", TranscriptFormat.statusFor(1, 0, 0, false));
        String ranges = TranscriptFormat.failedRanges(list);
        check("merge: partial status lists the failed time range",
                ranges.contains("00:55") && ranges.contains("01:55"));
    }

    private static void mergeSubSegments() {
        List<TranscriptFormat.Sub> subs = new ArrayList<>();
        subs.add(new TranscriptFormat.Sub(0, 2000, "第一句"));
        subs.add(new TranscriptFormat.Sub(2000, 4000, "第二句"));
        List<TranscriptFormat.Segment> list = new ArrayList<>();
        list.add(new TranscriptFormat.Segment(0, 0, 55000, "done",
                "第一句 第二句", subs));
        list.add(seg(1, 55000, 115000, "done", "整段没有分句"));
        list.add(seg(2, 115000, 175000, "failed", null));

        checkEq("merge: sub-segments get their own sentence-level stamps",
                "[00:00] 第一句\n[00:02] 第二句\n[00:55] 整段没有分句",
                TranscriptFormat.plainText(list));
        String annotated = TranscriptFormat.annotatedText(list);
        check("merge: annotated view keeps sub-segment stamps",
                annotated.contains("[00:00] 第一句") && annotated.contains("[00:02] 第二句"));
        check("merge: failed chunk still flagged once",
                annotated.contains("[01:55] （转写失败）"));
        check("merge: a chunk with empty subs falls back to its text",
                TranscriptFormat.plainText(List.of(
                        new TranscriptFormat.Segment(0, 0, 1000, "done", "fallback",
                                new ArrayList<>()))).equals("[00:00] fallback"));
    }

    private static void mergeSubSegmentsAcrossChunksOutOfOrder() {
        List<TranscriptFormat.Sub> first = new ArrayList<>();
        first.add(new TranscriptFormat.Sub(0, 1500, "A1"));
        first.add(new TranscriptFormat.Sub(1500, 3000, "A2"));
        List<TranscriptFormat.Sub> second = new ArrayList<>();
        second.add(new TranscriptFormat.Sub(55000, 57000, "B1"));
        List<TranscriptFormat.Segment> list = new ArrayList<>();
        // Deliberately out of order: formatting must order by chunk start, then
        // keep each chunk's sentence order.
        list.add(new TranscriptFormat.Segment(1, 55000, 115000, "done", "B1", second));
        list.add(new TranscriptFormat.Segment(0, 0, 55000, "done", "A1 A2", first));

        checkEq("merge: sub-segments order across chunks despite out-of-order input",
                "[00:00] A1\n[00:01] A2\n[00:55] B1",
                TranscriptFormat.plainText(list));
    }

    // ---- verbose_json parser ----------------------------------------------

    private static void verboseJsonSegments() {
        String json = "{\"text\":\"hello world\",\"segments\":["
                + "{\"start\":0.0,\"end\":1.25,\"text\":\"hello\"},"
                + "{\"start\":1.25,\"end\":2.5,\"text\":\"world \\\"quoted\\\"\"}]}";
        VerboseJson.Result r = VerboseJson.parse(json);
        checkEq("verbose_json: top-level text is kept", "hello world", r.text);
        checkEq("verbose_json: two segments are parsed", 2, r.segments.size());
        checkEq("verbose_json: first start is in seconds", 0.0,
                r.segments.get(0).startSec);
        checkEq("verbose_json: first end is in seconds", 1.25,
                r.segments.get(0).endSec);
        checkEq("verbose_json: escaped quotes are decoded",
                "world \"quoted\"", r.segments.get(1).text);

        List<TranscriptFormat.Sub> subs = VerboseJson.subSegments(r, 55000, 115000);
        checkEq("verbose_json: sub-segment count", 2, subs.size());
        checkEq("verbose_json: first sub is offset by the chunk start", 55000L,
                subs.get(0).startMs);
        checkEq("verbose_json: first sub end is offset by the chunk start", 56250L,
                subs.get(0).endMs);
        checkEq("verbose_json: second sub starts where the first ended", 56250L,
                subs.get(1).startMs);
        checkEq("verbose_json: second sub end is offset by the chunk start", 57500L,
                subs.get(1).endMs);
    }

    private static void verboseJsonFallbacksAndBounds() {
        VerboseJson.Result plain = VerboseJson.parse("{\"text\":\"hello world\"}");
        List<TranscriptFormat.Sub> one =
                VerboseJson.subSegments(plain, 1000, 5000);
        checkEq("verbose_json: no segments falls back to one sub covering the chunk",
                1, one.size());
        checkEq("verbose_json: fallback starts at the chunk start", 1000L,
                one.get(0).startMs);
        checkEq("verbose_json: fallback ends at the chunk end", 5000L,
                one.get(0).endMs);
        checkEq("verbose_json: fallback uses the top-level text", "hello world",
                one.get(0).text);

        checkEq("verbose_json: an empty response yields no subs", 0,
                VerboseJson.subSegments(VerboseJson.parse("{\"text\":\"\"}"),
                        0, 1000).size());

        VerboseJson.Result overrun = VerboseJson.parse("{\"segments\":["
                + "{\"start\":0,\"end\":999,\"text\":\"long\"}]}");
        List<TranscriptFormat.Sub> clamped =
                VerboseJson.subSegments(overrun, 0, 60000);
        checkEq("verbose_json: an overlong segment is clamped to the chunk end",
                60000L, clamped.get(0).endMs);

        VerboseJson.Result escaped = VerboseJson.parse(
                "{\"segments\":[{\"start\":1e-3,\"end\":2,\"text\":\"\\u4e2d\\u6587\"}]}");
        checkEq("verbose_json: unicode escapes decode", "中文",
                escaped.segments.get(0).text);
        checkEq("verbose_json: exponent numbers parse", 0.001,
                escaped.segments.get(0).startSec);

        boolean threw = false;
        try {
            VerboseJson.parse("not json");
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check("verbose_json: malformed body is rejected", threw);
    }

    // ---- request builders --------------------------------------------------

    private static final List<File> TEMP = new ArrayList<>();

    private static File temp(byte[] data, String suffix) throws IOException {
        File f = File.createTempFile("fast-transcribe", suffix);
        TEMP.add(f);
        Files.write(f.toPath(), data);
        return f;
    }

    private static byte[] bodyBytes(TranscribeRequest.Request r) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        r.body.writeTo(out);
        return out.toByteArray();
    }

    private static String bodyText(TranscribeRequest.Request r) throws IOException {
        return new String(bodyBytes(r), StandardCharsets.UTF_8);
    }

    /** Counts bytes without keeping them. */
    private static final class Counting extends OutputStream {
        long count;

        @Override public void write(int b) {
            count++;
        }

        @Override public void write(byte[] b, int off, int len) {
            count += len;
        }
    }

    private static long written(TranscribeRequest.Request r) throws IOException {
        Counting c = new Counting();
        r.body.writeTo(c);
        return c.count;
    }

    private static int indexOf(byte[] hay, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static void multipartBuilder() throws Exception {
        File audio = temp("RIFF-fake-wav-bytes".getBytes(StandardCharsets.US_ASCII), ".wav");
        TranscribeRequest.Request r = TranscribeRequest.transcriptions(
                "https://api.example.com/v1", "sk-SECRET-KEY", "test-model", "", "",
                "seg-0000.wav", "audio/wav", audio);
        String body = bodyText(r);

        checkEq("build: transcriptions endpoint URL",
                "https://api.example.com/v1/audio/transcriptions", r.url);
        check("build: multipart content type carries the boundary",
                r.contentType.startsWith("multipart/form-data; boundary="));
        check("build: multipart has the model field",
                body.contains("name=\"model\"") && body.contains("test-model"));
        check("build: multipart has the file part",
                body.contains("name=\"file\"") && body.contains("filename=\"seg-0000.wav\"")
                        && body.contains("RIFF-fake-wav-bytes"));
        check("build: empty language is omitted", !body.contains("name=\"language\""));
        check("build: response_format is verbose_json",
                body.contains("name=\"response_format\"")
                        && body.contains("verbose_json"));
        check("build: empty prompt is omitted", !body.contains("name=\"prompt\""));

        TranscribeRequest.Request withLang = TranscribeRequest.transcriptions(
                "https://api.example.com/v1", "", "test-model", "zh", "OneZion Connect",
                "seg.wav", "audio/wav", audio);
        String withLangBody = bodyText(withLang);
        check("build: non-empty language is sent",
                withLangBody.contains("name=\"language\"") && withLangBody.contains("zh"));
        check("build: non-empty prompt is sent",
                withLangBody.contains("name=\"prompt\"")
                        && withLangBody.contains("OneZion Connect"));
        check("build: empty key adds no Authorization header",
                !withLang.headers.containsKey("Authorization"));

        File m4a = temp(new byte[] { 0, 0, 0, 24, 'f', 't', 'y', 'p' }, ".m4a");
        String m4aBody = bodyText(TranscribeRequest.transcriptions(
                "https://api.example.com/v1", "", "m", "", "",
                m4a.getName(), ChunkFile.mimeOf(m4a), m4a));
        check("build: an m4a chunk is sent as audio/mp4",
                m4aBody.contains("Content-Type: audio/mp4"));
    }

    private static void macRelayBuilder() throws Exception {
        File audio = temp("RIFF-fake-wav-bytes".getBytes(StandardCharsets.US_ASCII), ".wav");
        TranscribeRequest.Request r = TranscribeRequest.macRelay(
                "http://100.64.0.10:8766/", "groq/whisper-large-v3", "zh",
                "OneZion Connect", "seg-0000.wav", "audio/wav", audio);
        String body = bodyText(r);

        checkEq("relay: Mac base URL is joined to the relay route",
                "http://100.64.0.10:8766/v1/asr/transcriptions", r.url);
        check("relay: multipart carries the boundary",
                r.contentType.startsWith("multipart/form-data; boundary="));
        check("relay: model is the Groq default when none is stored",
                body.contains("name=\"model\"")
                        && body.contains(TranscribeRequest.DEFAULT_MAC_MODEL));
        check("relay: verbose_json is requested",
                body.contains("name=\"response_format\"")
                        && body.contains("verbose_json"));
        check("relay: prompt is sent", body.contains("name=\"prompt\"")
                && body.contains("OneZion Connect"));
        check("relay: language is sent when set", body.contains("name=\"language\"")
                && body.contains("zh"));
        check("relay: file part is present", body.contains("name=\"file\"")
                && body.contains("RIFF-fake-wav-bytes"));
        check("relay: no provider key is attached in this mode",
                !r.headers.containsKey("Authorization"));

        String emptyPrompt = bodyText(TranscribeRequest.macRelay(
                "http://127.0.0.1:8766", "m", "", "",
                "seg.wav", "audio/wav", audio));
        check("relay: empty prompt is omitted", !emptyPrompt.contains("name=\"prompt\""));
    }

    private static void chatAudioBuilder() throws Exception {
        byte[] wav = new byte[] { 82, 73, 70, 70, 1, 2, 3, 4, 5 };
        TranscribeRequest.Request r = TranscribeRequest.chatAudio(
                "https://api.example.com/v1", "sk-SECRET-KEY",
                "gpt-4o-audio-preview", temp(wav, ".wav"));
        String body = bodyText(r);

        checkEq("build: chat endpoint URL",
                "https://api.example.com/v1/chat/completions", r.url);
        check("build: chat JSON carries the model", body.contains("\"model\"")
                && body.contains("gpt-4o-audio-preview"));
        check("build: chat JSON carries input_audio",
                body.contains("\"input_audio\"") && body.contains("\"format\":\"wav\""));
        check("build: chat JSON carries the base64 WAV payload",
                body.contains(Base64.getEncoder().encodeToString(wav)));
        check("build: chat temperature is zero", body.contains("\"temperature\":0"));
        check("build: chat asks for verbatim words in the original language",
                body.contains("verbatim") && body.contains("original language")
                        && (body.contains("Do not summarize") || body.contains("no summary")));
        check("build: chat content type is JSON",
                r.contentType.startsWith("application/json"));
    }

    private static void keyNeverEscapesTheHeader() throws Exception {
        String key = "sk-SECRET-KEY";
        File wav = temp("abc".getBytes(StandardCharsets.US_ASCII), ".wav");
        TranscribeRequest.Request multipart = TranscribeRequest.transcriptions(
                "https://api.example.com/v1", key, "test-model", "zh", "OneZion Connect",
                "seg.wav", "audio/wav", wav);
        TranscribeRequest.Request chat = TranscribeRequest.chatAudio(
                "https://api.example.com/v1", key, "gpt-4o-audio-preview", wav);

        checkEq("key: only the Authorization header value carries it",
                "Bearer " + key, multipart.headers.get("Authorization"));
        checkEq("key: chat request also uses Authorization",
                "Bearer " + key, chat.headers.get("Authorization"));
        check("key: multipart toString has no key",
                !multipart.toString().contains(key));
        check("key: chat toString has no key", !chat.toString().contains(key));
        check("key: multipart body has no key", !bodyText(multipart).contains(key));
        check("key: chat body has no key", !bodyText(chat).contains(key));
        checkEq("key: store records only the endpoint host",
                "api.example.com",
                TranscribeRequest.hostOf("https://api.example.com/v1/audio/transcriptions"));
    }

    // ---- streamed bodies: Content-Length == bytes written --------------------

    private static void contentLengthMatchesWrittenBytes() throws Exception {
        Random rnd = new Random(7);
        int[] sizes = { 1, 2, 3, 4, 5, 6, 7, 8, 1000, 65535, 65536, 65537, 200_001 };
        boolean multipartLen = true;
        boolean relayLen = true;
        boolean chatLen = true;
        boolean filePayload = true;
        boolean chatPayload = true;
        for (int n : sizes) {
            byte[] data = new byte[n];
            rnd.nextBytes(data);
            File f = temp(data, ".m4a");

            TranscribeRequest.Request m = TranscribeRequest.transcriptions(
                    "https://api.example.com/v1", "k", "whisper-large-v3", "zh",
                    "提示词 OneZion Connect", f.getName(), "audio/mp4", f);
            if (written(m) != m.body.length()) multipartLen = false;

            TranscribeRequest.Request r = TranscribeRequest.macRelay(
                    "http://127.0.0.1:1", "groq/whisper-large-v3", "",
                    "中文提示", f.getName(), "audio/mp4", f);
            if (written(r) != r.body.length()) relayLen = false;
            byte[] all = bodyBytes(r);
            byte[] fileHeader = "Content-Type: audio/mp4\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII);
            int at = indexOf(all, fileHeader, 0);
            if (at < 0) {
                filePayload = false;
            } else {
                int start = at + fileHeader.length;
                byte[] payload = Arrays.copyOfRange(all, start, start + n);
                String rest = new String(all, start + n, all.length - start - n,
                        StandardCharsets.US_ASCII);
                if (!Arrays.equals(data, payload) || !rest.startsWith("\r\n--")
                        || !rest.endsWith("--\r\n")) {
                    filePayload = false;
                }
            }

            TranscribeRequest.Request c = TranscribeRequest.chatAudio(
                    "https://api.example.com/v1", "k", "gpt-4o-audio-preview", f);
            if (written(c) != c.body.length()) chatLen = false;
            String json = bodyText(c);
            int d = json.indexOf("\"data\":\"") + 8;
            int e = json.indexOf('"', d);
            byte[] decoded = Base64.getDecoder().decode(json.substring(d, e));
            if (!Arrays.equals(data, decoded)) chatPayload = false;
        }
        check("length: multipart Content-Length equals bytes written for 13 sizes",
                multipartLen);
        check("length: relay Content-Length equals bytes written for 13 sizes", relayLen);
        check("length: chat-audio Content-Length equals bytes written for 13 sizes",
                chatLen);
        check("length: the multipart file part carries the file bytes unchanged",
                filePayload);
        check("length: the chat-audio base64 decodes to the file bytes", chatPayload);
        checkEq("length: base64 of 0..5 bytes", "0,4,4,4,8,8",
                TranscribeRequest.base64Length(0) + "," + TranscribeRequest.base64Length(1)
                        + "," + TranscribeRequest.base64Length(2) + ","
                        + TranscribeRequest.base64Length(3) + ","
                        + TranscribeRequest.base64Length(4) + ","
                        + TranscribeRequest.base64Length(5));

        File changing = temp(new byte[1000], ".wav");
        TranscribeRequest.Request grown = TranscribeRequest.macRelay(
                "http://127.0.0.1:1", "m", "", "", "c.wav", "audio/wav", changing);
        try (FileOutputStream append = new FileOutputStream(changing, true)) {
            append.write(new byte[10]);
        }
        boolean threw = false;
        try {
            written(grown);
        } catch (IOException expected) {
            threw = true;
        }
        check("length: a chunk that grew after the length was taken fails", threw);

        File shrinking = temp(new byte[1000], ".wav");
        TranscribeRequest.Request shrunk = TranscribeRequest.chatAudio(
                "https://api.example.com/v1", "k", "m", shrinking);
        Files.write(shrinking.toPath(), new byte[10]);
        threw = false;
        try {
            written(shrunk);
        } catch (IOException expected) {
            threw = true;
        }
        check("length: a chunk that shrank after the length was taken fails", threw);

        File empty = temp(new byte[0], ".wav");
        threw = false;
        try {
            TranscribeRequest.macRelay("http://127.0.0.1:1", "m", "", "", "e.wav",
                    "audio/wav", empty);
        } catch (IOException expected) {
            threw = true;
        }
        check("length: an empty chunk file is refused before any request", threw);
    }

    /**
     * A 160 MB sparse chunk against a 96 MB heap: building and writing every
     * body shape must stream, never hold the file (or its base64) in memory.
     */
    private static void bodiesStreamLargeFiles() throws Exception {
        long size = 160L * 1024 * 1024;
        File big = File.createTempFile("fast-transcribe-big", ".wav");
        TEMP.add(big);
        try (RandomAccessFile raf = new RandomAccessFile(big, "rw")) {
            raf.setLength(size);
        }
        long heap = Runtime.getRuntime().maxMemory();
        check("stream: the test heap is smaller than the chunk (" + (heap >> 20) + " MB)",
                heap < size);
        boolean ok;
        try {
            TranscribeRequest.Request m = TranscribeRequest.transcriptions(
                    "https://api.example.com/v1", "k", "m", "", "", "big.wav", "audio/wav", big);
            TranscribeRequest.Request c = TranscribeRequest.chatAudio(
                    "https://api.example.com/v1", "k", "m", big);
            ok = written(m) == m.body.length() && written(c) == c.body.length()
                    && c.body.length() > TranscribeRequest.base64Length(size);
        } catch (OutOfMemoryError oom) {
            ok = false;
        }
        check("stream: 160 MB multipart and chat-audio bodies stream within the heap", ok);
    }

    // ---- HTTP senders over loopback -----------------------------------------

    /** Loopback stand-in for the Mac relay / a provider; records what arrived. */
    private static final class Fake implements AutoCloseable {
        final HttpServer http;
        final String base;
        volatile boolean keepBody = true;
        volatile int status = 200;
        volatile String reply = "{\"text\":\"你好 世界\",\"segments\":["
                + "{\"start\":0.0,\"end\":1.5,\"text\":\"你好\"},"
                + "{\"start\":1.5,\"end\":3.0,\"text\":\"世界\"}]}";
        volatile String retryAfter;
        volatile String path;
        volatile String contentLength;
        volatile String chunked;
        volatile String token;
        volatile String auth;
        volatile long received;
        volatile byte[] body;

        Fake() throws IOException {
            http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            http.createContext("/", ex -> {
                path = ex.getRequestURI().getPath();
                contentLength = ex.getRequestHeaders().getFirst("Content-Length");
                chunked = ex.getRequestHeaders().getFirst("Transfer-Encoding");
                token = ex.getRequestHeaders().getFirst("X-PhoneClip-Token");
                auth = ex.getRequestHeaders().getFirst("Authorization");
                ByteArrayOutputStream keep = new ByteArrayOutputStream();
                long n = 0;
                try (InputStream in = ex.getRequestBody()) {
                    byte[] buf = new byte[65536];
                    int r;
                    while ((r = in.read(buf)) > 0) {
                        n += r;
                        if (keepBody) keep.write(buf, 0, r);
                    }
                }
                received = n;
                body = keepBody ? keep.toByteArray() : null;
                if (retryAfter != null) ex.getResponseHeaders().add("Retry-After", retryAfter);
                byte[] out = reply.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(status, out.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(out);
                }
            });
            http.start();
            base = "http://127.0.0.1:" + http.getAddress().getPort();
        }

        @Override public void close() {
            http.stop(0);
        }
    }

    private static void relayStreamsOverHttp() throws Exception {
        byte[] data = new byte[300_001];
        new Random(11).nextBytes(data);
        File chunk = temp(data, ".m4a");
        try (Fake fake = new Fake()) {
            MacRelaySegmentTranscriber relay = new MacRelaySegmentTranscriber(
                    fake.base, "phone-token", "groq/whisper-large-v3", "zh", "OneZion Connect");
            VerboseJson.Result result = relay.transcribe(chunk);
            TranscribeRequest.Request expected = TranscribeRequest.macRelay(fake.base,
                    "groq/whisper-large-v3", "zh", "OneZion Connect", chunk.getName(),
                    "audio/mp4", chunk);
            checkEq("http: relay posts to /v1/asr/transcriptions", "/v1/asr/transcriptions",
                    fake.path);
            checkEq("http: relay sends a fixed Content-Length equal to the body length",
                    String.valueOf(expected.body.length()), fake.contentLength);
            checkEq("http: relay Content-Length equals the bytes the server received",
                    Long.parseLong(fake.contentLength), fake.received);
            checkEq("http: relay body is not chunked", null, fake.chunked);
            checkEq("http: relay authenticates with the Mac token", "phone-token", fake.token);
            checkEq("http: relay sends no provider Authorization", null, fake.auth);
            check("http: relay body carries the m4a bytes unchanged",
                    indexOf(fake.body, data, 0) > 0);
            checkEq("http: relay parses the verbose_json reply", 2, result.segments.size());

            fake.status = 429;
            fake.retryAfter = "7";
            Http.MacHttpError limited = null;
            try {
                relay.transcribe(chunk);
            } catch (Http.MacHttpError e) {
                limited = e;
            }
            check("http: relay 429 surfaces as MacHttpError", limited != null);
            checkEq("http: relay 429 keeps Retry-After", "7",
                    limited == null ? null : limited.headers.get("Retry-After"));

            fake.status = 200;
            fake.retryAfter = null;
            fake.keepBody = false;
            long size = 160L * 1024 * 1024;
            File big = File.createTempFile("fast-transcribe-relay", ".wav");
            TEMP.add(big);
            try (RandomAccessFile raf = new RandomAccessFile(big, "rw")) {
                raf.setLength(size);
            }
            boolean streamed;
            try {
                relay.transcribe(big);
                streamed = fake.received > size
                        && String.valueOf(fake.received).equals(fake.contentLength);
            } catch (OutOfMemoryError oom) {
                streamed = false;
            }
            check("http: a 160 MB relay upload streams within the heap", streamed);
        }

        int port;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = probe.getLocalPort();
        }
        String message = null;
        try {
            new MacRelaySegmentTranscriber("http://127.0.0.1:" + port, "t", "m", "", "")
                    .transcribe(chunk);
        } catch (IOException e) {
            message = e.getMessage();
        }
        checkEq("http: a refused connection reads 连不上 Mac", "连不上 Mac", message);
    }

    private static void directModesStreamOverHttp() throws Exception {
        byte[] data = new byte[70_003];
        new Random(13).nextBytes(data);
        File chunk = temp(data, ".wav");
        try (Fake fake = new Fake()) {
            TranscriptionsSegmentTranscriber direct = new TranscriptionsSegmentTranscriber(
                    fake.base + "/v1", "sk-test", "whisper-large-v3", "", "");
            VerboseJson.Result result = direct.transcribe(chunk);
            checkEq("http: direct mode posts to /v1/audio/transcriptions",
                    "/v1/audio/transcriptions", fake.path);
            checkEq("http: direct Content-Length equals the bytes received",
                    String.valueOf(fake.received), fake.contentLength);
            checkEq("http: direct body is not chunked", null, fake.chunked);
            checkEq("http: direct mode sends the Bearer key", "Bearer sk-test", fake.auth);
            checkEq("http: direct mode parses verbose_json", 2, result.segments.size());

            fake.reply = "{\"choices\":[{\"message\":{\"content\":\"hi\"}}]}";
            TranscribeRequest.Request chat = TranscribeRequest.chatAudio(
                    fake.base + "/v1", "sk-test", "gpt-4o-audio-preview", chunk);
            String reply = TranscribeHttp.post(chat);
            checkEq("http: chat-audio posts to /v1/chat/completions", "/v1/chat/completions",
                    fake.path);
            checkEq("http: chat-audio Content-Length equals the body length",
                    String.valueOf(chat.body.length()), fake.contentLength);
            checkEq("http: chat-audio Content-Length equals the bytes received",
                    chat.body.length(), fake.received);
            String json = new String(fake.body, StandardCharsets.UTF_8);
            int d = json.indexOf("\"data\":\"") + 8;
            byte[] decoded = Base64.getDecoder().decode(json.substring(d, json.indexOf('"', d)));
            check("http: chat-audio base64 on the wire decodes to the chunk",
                    Arrays.equals(data, decoded));
            check("http: chat-audio returns the reply body", reply.contains("\"hi\""));
        }
    }

    // ---- AAC encoder loop policy ------------------------------------------

    /**
     * Scriptable stand-in for MediaCodec + MediaMuxer. Every dequeue advances
     * a simulated clock by its 10 ms timeout. A hard call cap turns an endless
     * spin into a recorded failure instead of a hung test.
     */
    private static class FakeCodec implements AacEncodeLoop.Codec {
        static final int CALL_CAP = 200_000;
        long now;
        int calls;
        boolean spun;
        int releases;
        int finishes;
        int queuedSamples;
        long eosPts = -1;
        boolean eosQueued;
        long inputEveryMs;       // 0 = always available, <0 = never
        long nextInputAt;
        boolean emitOutput = true;
        int outputsAfterEos = 3;
        boolean formatSent;
        int formatChanges;
        RuntimeException throwOnWrite;

        long nowMs() {
            return now;
        }

        private void tick() {
            now += 10;
            if (++calls > CALL_CAP) {
                spun = true;
                throw new IllegalStateException("spun");
            }
        }

        @Override public int dequeueInput(long timeoutUs) {
            tick();
            if (inputEveryMs < 0) return -1;
            if (now < nextInputAt) return -1;
            nextInputAt = now + inputEveryMs;
            return 0;
        }

        @Override public int queueInput(int index, short[] pcm, int offset, int count,
                                        long ptsUs) {
            queuedSamples += count;
            return count;
        }

        @Override public void queueEndOfStream(int index, long ptsUs) {
            eosQueued = true;
            eosPts = ptsUs;
        }

        @Override public int dequeueOutput(long timeoutUs) {
            tick();
            if (!emitOutput || !eosQueued) return AacEncodeLoop.TRY_AGAIN;
            if (!formatSent) {
                formatSent = true;
                return AacEncodeLoop.FORMAT_CHANGED;
            }
            return 0;
        }

        @Override public boolean outputFormatChanged() {
            formatChanges++;
            return formatChanges == 1;
        }

        @Override public boolean writeOutput(int index) {
            if (throwOnWrite != null) throw throwOnWrite;
            return --outputsAfterEos <= 0;
        }

        @Override public boolean finish() {
            finishes++;
            return true;
        }

        @Override public void release() {
            releases++;
        }
    }

    private static boolean runLoop(FakeCodec codec, int samples) {
        return AacEncodeLoop.encode(codec, new short[samples], 0, samples,
                AacEncodeLoop.NO_PROGRESS_TIMEOUT_MS, codec::nowMs);
    }

    private static void encoderLoop() {
        long timeout = AacEncodeLoop.NO_PROGRESS_TIMEOUT_MS;

        FakeCodec happy = new FakeCodec();
        boolean ok = runLoop(happy, 10_000);
        check("aac: a healthy codec encodes the chunk", ok);
        checkEq("aac: every sample is queued", 10_000, happy.queuedSamples);
        checkEq("aac: EOS carries the pts after the last sample",
                10_000L * 1_000_000L / AudioSegmenter.SAMPLE_RATE, happy.eosPts);
        checkEq("aac: success stops the muxer once", 1, happy.finishes);
        checkEq("aac: success releases codec and muxer once", 1, happy.releases);

        // Review R2: no input buffer ever comes back. The old loop only timed
        // out after all input was queued, so it spun forever here.
        FakeCodec stuck = new FakeCodec();
        stuck.inputEveryMs = -1;
        boolean stuckOk = runLoop(stuck, 10_000);
        check("aac: a codec that never returns an input buffer does not spin",
                !stuck.spun);
        check("aac: ... and gives up (falls back to WAV)", !stuckOk);
        check("aac: ... within the no-progress timeout (" + stuck.now + " ms simulated)",
                stuck.now <= timeout + 100);
        checkEq("aac: ... and releases codec and muxer", 1, stuck.releases);
        checkEq("aac: ... without finishing the muxer", 0, stuck.finishes);

        // Codec2-style: no output until EOS, input buffers arrive slowly. Input
        // progress must refresh the deadline, or a long chunk never encodes.
        FakeCodec slow = new FakeCodec();
        slow.inputEveryMs = 1000;
        boolean slowOk = runLoop(slow, AacEncodeLoop.INPUT_SAMPLES * 40);
        check("aac: input progress keeps a slow encode alive past the timeout ("
                + slow.now + " ms simulated)", slowOk && slow.now > timeout);

        FakeCodec mute = new FakeCodec();
        mute.emitOutput = false;
        boolean muteOk = runLoop(mute, 10_000);
        check("aac: no output after EOS times out instead of spinning",
                !muteOk && !mute.spun && mute.now <= timeout + 1000);
        checkEq("aac: ... and releases once", 1, mute.releases);

        FakeCodec broken = new FakeCodec();
        broken.throwOnWrite = new IllegalStateException("codec died");
        boolean brokenOk = runLoop(broken, 10_000);
        check("aac: a codec exception falls back to WAV", !brokenOk);
        checkEq("aac: ... and still releases codec and muxer", 1, broken.releases);

        FakeCodec twice = new FakeCodec() {
            @Override public int dequeueOutput(long timeoutUs) {
                int r = super.dequeueOutput(timeoutUs);
                if (r == 0 && formatChanges == 1) return AacEncodeLoop.FORMAT_CHANGED;
                return r;
            }
        };
        check("aac: a second format change fails the chunk", !runLoop(twice, 10_000));

        FakeCodec cancelled = new FakeCodec();
        cancelled.inputEveryMs = -1;
        Thread.currentThread().interrupt();
        boolean cancelledOk = runLoop(cancelled, 10_000);
        boolean stillInterrupted = Thread.interrupted();
        check("aac: an interrupt stops the loop at once",
                !cancelledOk && cancelled.calls <= 2);
        check("aac: ... and keeps the interrupt for the caller", stillInterrupted);
        checkEq("aac: ... and releases once", 1, cancelled.releases);
    }

    // ---- job segment state machine -----------------------------------------

    private static Set<Integer> setOf(Integer... values) {
        return new HashSet<>(Arrays.asList(values));
    }

    /**
     * Review R1: a retry whose source cannot be reopened. The decode thread
     * never emits a chunk, so every retried segment is still pending with no
     * file. It must end failed, and the job must reach a terminal status.
     */
    private static void jobRetryUnreadableSourceFinishes() {
        JobSegments s = new JobSegments();
        Set<Integer> retry = s.restore(List.of(
                seg(0, 0, 30_000, "done", "第一段"),
                seg(1, 30_000, 330_000, "failed", null),
                seg(2, 330_000, 400_000, "failed", null)));
        checkEq("job: stored retry targets the failed segments", setOf(1, 2), retry);
        checkEq("job: retried segments start pending", "pending", s.at(1).status);
        checkEq("job: done text survives the restore", "第一段", s.at(0).text);
        checkEq("job: still running while the decode pass is open", null,
                s.terminalStatus(false, 0, false));

        // decode thread: openFileDescriptor threw, nothing was emitted
        int stranded = s.failStranded();
        checkEq("job: both retried segments are failed when the source is unreadable",
                2, stranded);
        checkEq("job: segment 1 is failed", "failed", s.at(1).status);
        checkEq("job: the done segment is untouched", "done", s.at(0).status);
        checkEq("job: the job finishes partial, never stays running", "partial",
                s.terminalStatus(true, 0, true));

        JobSegments all = new JobSegments();
        all.restore(List.of(seg(0, 0, 30_000, "failed", null),
                seg(1, 30_000, 60_000, "failed", null)));
        all.failStranded();
        checkEq("job: an unreadable retry with nothing done finishes failed", "failed",
                all.terminalStatus(true, 0, true));
    }

    private static void jobStateMachine() {
        JobSegments s = new JobSegments();
        JobSegments.Seg a = s.add(0, 0, 30_000);
        JobSegments.Seg b = s.add(1, 30_000, 330_000);
        a.status = JobSegments.DONE;
        b.file = new File("chunk-0001.m4a"); // uploading
        checkEq("job: an in-flight chunk is not stranded", 0, s.failStranded());
        checkEq("job: an in-flight upload keeps the job running", null,
                s.terminalStatus(true, 1, false));
        b.status = JobSegments.DONE;
        b.file = null;
        checkEq("job: all done without error is done", "done",
                s.terminalStatus(true, 0, false));
        checkEq("job: all done with a recorded error is partial", "partial",
                s.terminalStatus(true, 0, true));

        JobSegments live = new JobSegments();
        JobSegments.Seg f = live.add(0, 0, 30_000);
        f.status = JobSegments.FAILED;
        f.text = "stale";
        RetryAfter.Budget oldBudget = f.rateBudget;
        live.add(1, 30_000, 60_000).status = JobSegments.DONE;
        checkEq("job: live retry resets only failed segments", setOf(0),
                live.resetForRetry());
        checkEq("job: ... to pending", "pending", f.status);
        checkEq("job: ... clearing old text", null, f.text);
        check("job: ... with a fresh 429 budget", f.rateBudget != oldBudget);

        JobSegments interrupted = new JobSegments();
        Set<Integer> again = interrupted.restore(List.of(
                seg(0, 0, 30_000, "done", "x"),
                seg(1, 30_000, 330_000, "pending", null),
                seg(2, 330_000, 400_000, "failed", null)));
        checkEq("job: a stored retry also redoes segments a killed run left pending",
                setOf(1, 2), again);
        checkEq("job: a record with nothing left to redo has no retry targets", setOf(),
                new JobSegments().restore(List.of(seg(0, 0, 1000, "done", "x"))));

        JobSegments.Seg matched = interrupted.retryTarget(again, 1, 30_000, 330_000);
        checkEq("job: a retry chunk with the stored range is matched", 1,
                matched == null ? -1 : matched.i);
        checkEq("job: a retry chunk whose range moved is not matched", null,
                interrupted.retryTarget(again, 1, 30_000, 329_950));
        checkEq("job: a chunk outside the retry set is skipped", null,
                interrupted.retryTarget(again, 0, 0, 30_000));
        // decode finished but chunk 2 never matched (e.g. the file changed)
        if (matched != null) matched.file = new File("c1.m4a");
        checkEq("job: a retry segment the decoder never produced is stranded", 1,
                interrupted.failStranded());
        checkEq("job: ... and it is failed", "failed", interrupted.at(2).status);
        checkEq("job: ... while the matched upload stays pending", "pending",
                interrupted.at(1).status);
    }

    /**
     * R6: one asynchronous start per source Uri + launch token.
     *
     * Every claim/attach decision the Activity makes lives in this pure ledger
     * so a configuration change during the probe/start window is host-tested
     * without an Android runtime: the first caller owns the start, a second
     * caller sees PENDING and waits, the job id makes it an ATTACH, a failed
     * worker reports its reason to the recreated instance, and the key frees
     * once the job is bound or has finished.
     */
    private static void startLedger() {
        String a = StartLedger.keyOf("content://p/1", "tok");
        checkEq("start: the same source and token share a key", a,
                StartLedger.keyOf("content://p/1", "tok"));
        check("start: a different launch token is a different start",
                !a.equals(StartLedger.keyOf("content://p/1", "other")));
        check("start: a different source is a different start",
                !a.equals(StartLedger.keyOf("content://p/2", "tok")));
        checkEq("start: a missing source has no key", null,
                StartLedger.keyOf(null, "tok"));

        StartLedger ledger = new StartLedger();
        checkEq("start: the first claim owns the start", StartLedger.Claim.OWNER,
                ledger.claim(a).kind);
        checkEq("start: a second claim while the worker runs is pending",
                StartLedger.Claim.PENDING, ledger.claim(a).kind);
        checkEq("start: lookup while pending is pending",
                StartLedger.Claim.PENDING, ledger.lookup(a).kind);

        ledger.started(a, "job-1");
        StartLedger.Claim job = ledger.claim(a);
        checkEq("start: once the job id is recorded, the next claim attaches",
                StartLedger.Claim.JOB, job.kind);
        checkEq("start: ... to the job the first worker created", "job-1", job.jobId);

        ledger.clearIf(a, "other-job");
        checkEq("start: clearing a different job id leaves the entry alone",
                StartLedger.Claim.JOB, ledger.lookup(a).kind);
        ledger.clearIf(a, "job-1");
        checkEq("start: clearing the recorded job id frees the key",
                StartLedger.Claim.NONE, ledger.lookup(a).kind);
        checkEq("start: a freed key can own a new start",
                StartLedger.Claim.OWNER, ledger.claim(a).kind);

        StartLedger failing = new StartLedger();
        String b = StartLedger.keyOf("content://p/2", "tok");
        failing.claim(b);
        failing.failed(b, "打不开");
        StartLedger.Claim bad = failing.claim(b);
        checkEq("start: a failed start is reported to the next instance",
                StartLedger.Claim.FAILED, bad.kind);
        checkEq("start: ... with the worker's reason", "打不开", bad.error);
        failing.clear(b);
        checkEq("start: once the error is shown, the key can start again",
                StartLedger.Claim.OWNER, failing.claim(b).kind);

        StartLedger unkeyed = new StartLedger();
        checkEq("start: an unkeyed start always owns", StartLedger.Claim.OWNER,
                unkeyed.claim(null).kind);
        checkEq("start: an unkeyed start cannot be looked up",
                StartLedger.Claim.NONE, unkeyed.lookup(null).kind);
    }

    /** Text of the first brace block after {@code needle}, braces balanced. */
    private static String blockAfter(String src, String needle) {
        int at = src.indexOf(needle);
        if (at < 0) return "";
        int open = src.indexOf('{', at + needle.length());
        return open < 0 ? "" : bracedBlock(src, open);
    }

    /** Text inside the brace at {@code openBrace}, exclusive; "" if unbalanced. */
    private static String bracedBlock(String src, int openBrace) {
        if (openBrace < 0 || openBrace >= src.length() || src.charAt(openBrace) != '{') return "";
        int depth = 0;
        for (int i = openBrace; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return src.substring(openBrace + 1, i);
            }
        }
        return "";
    }

    /** The owner-facing R1 message and the job wiring the pure tests rely on. */
    private static void sourceGuards() throws Exception {
        String res = System.getProperty("ft.res");
        String src = System.getProperty("ft.src");
        if (res == null || src == null) {
            check("guard: ft.res / ft.src properties are set", false);
            return;
        }
        String strings = new String(Files.readAllBytes(new File(res).toPath()),
                StandardCharsets.UTF_8);
        check("guard: the unreadable-source message is exact",
                strings.contains("<string name=\"transcribe_source_unreadable\">"
                        + "原文件已不可读，请重新分享后重试</string>"));
        String job = new String(Files.readAllBytes(new File(src, "TranscribeJob.java").toPath()),
                StandardCharsets.UTF_8);
        check("guard: the job fails stranded segments when the decode pass ends",
                job.contains("segs.failStranded()"));
        check("guard: the job finishes through the pure terminal status",
                job.contains("segs.terminalStatus("));
        check("guard: the job matches retry chunks by index and range",
                job.contains("segs.retryTarget("));
        check("guard: the job picks the segmentation plan per mode",
                job.contains("AudioSegmenter.planFor("));
        check("guard: the job asks ChunkFile whether to encode a chunk",
                job.contains("ChunkFile.tryAac(mode, index)"));
        String activity = new String(Files.readAllBytes(
                new File(src, "TranscribeActivity.java").toPath()), StandardCharsets.UTF_8);
        check("guard: the activity reads name/type/size off the main thread",
                activity.contains("\"transcribe-source\""));
        check("guard: the activity opens the source and starts the job off the main thread",
                activity.contains("\"transcribe-start\""));
        check("guard: the activity no longer queries the provider in validSource",
                !activity.contains("private boolean validSource("));
        check("guard: the activity keys a start by source Uri + launch token",
                activity.contains("StartLedger.keyOf(")
                        && activity.contains("TranscribeLaunch.EXTRA_TRUST"));
        check("guard: the activity claims the key before the start worker runs",
                activity.contains("STARTS.claim("));
        check("guard: the worker records the started job in the ledger",
                activity.contains("STARTS.started("));
        check("guard: a failed start records its reason for a recreated activity",
                activity.contains("STARTS.failed("));
        check("guard: a recreated activity attaches instead of starting a second job",
                activity.contains("STARTS.lookup(")
                        && activity.contains("attach(claim.jobId)"));
        check("guard: a bound start frees its ledger key",
                activity.contains("STARTS.clear(") || activity.contains("STARTS.clearIf("));
        check("guard: the activity still saves a bound job id for recreation",
                activity.contains("out.putString(STATE_JOB_ID, job.id)"));

        // SF-1: the file-wide substrings above survive deletion of the actual
        // non-OWNER branch (attachStart and awaitStart still contain them).
        // Parse startJob's own gate and body so removing the branch — or
        // starting a job from it instead of attaching — fails here.
        String startJob = blockAfter(activity,
                "private void startJob(Source src, String startKey)");
        Matcher gate = Pattern.compile(
                "if\\s*\\(\\s*claim\\.kind\\s*!=\\s*StartLedger\\.Claim\\.OWNER\\s*\\)\\s*\\{")
                .matcher(startJob);
        boolean hasGate = gate.find();
        String gateBody = hasGate ? bracedBlock(startJob, gate.end() - 1) : "";
        int workerAt = startJob.indexOf("new Thread(");
        int jobStartAt = startJob.indexOf("TranscribeJob.start(");
        check("guard: startJob gates on the ledger decision before anything starts",
                hasGate && workerAt > gate.start() && jobStartAt > gate.start());
        check("guard: the non-owner branch attaches to the existing start",
                gateBody.contains("attachStart(startKey, claim);"));
        check("guard: the non-owner branch returns instead of falling into the worker",
                gateBody.contains("return;"));
        check("guard: the non-owner branch starts no job itself",
                !gateBody.contains("TranscribeJob.start(")
                        && !gateBody.contains("\"transcribe-start\"")
                        && !gateBody.contains("new Thread(")
                        && !gateBody.contains("startJob("));
    }

    public static void main(String[] args) throws Exception {
        try {
            segmenterHourIsBoundedAndContiguous();
            segmenterStructuralBound();
            segmenterFirstCutWindow();
            segmenterLaterCutWindow();
            segmenterShortInputIsOneSegment();
            segmenterExactMillisecondsAndRemainder();
            segmenterMergesShortTail();
            segmenterChatAudioPlan();
            chunkFileSelection();
            firstChunkSkipsEncode();
            sourcePolicy();
            retryAfterParsing();
            retryBudget();
            wavHeader();
            wavFile();
            mergeOrdersOutOfOrderSegments();
            mergeFlagsPartialFailure();
            mergeSubSegments();
            mergeSubSegmentsAcrossChunksOutOfOrder();
            verboseJsonSegments();
            verboseJsonFallbacksAndBounds();
            multipartBuilder();
            macRelayBuilder();
            chatAudioBuilder();
            keyNeverEscapesTheHeader();
            contentLengthMatchesWrittenBytes();
            bodiesStreamLargeFiles();
            relayStreamsOverHttp();
            directModesStreamOverHttp();
            encoderLoop();
            jobRetryUnreadableSourceFinishes();
            jobStateMachine();
            startLedger();
            sourceGuards();
        } catch (Throwable t) {
            check("unexpected " + t, false);
            t.printStackTrace(System.out);
        } finally {
            for (File f : TEMP) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        System.out.println();
        System.out.println((passed + failed) + " checks, " + passed + " passed, "
                + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
