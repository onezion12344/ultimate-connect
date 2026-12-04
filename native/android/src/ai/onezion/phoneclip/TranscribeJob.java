package ai.onezion.phoneclip;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One transcription run: the decoder thread cuts chunks (chunk 0 as WAV for a
 * fast first result, later chunks as AAC m4a with WAV fallback; chat-audio
 * always WAV), two upload workers transcribe them, results stay in source
 * order and every transition is checkpointed to {@link TranscriptStore}.
 *
 * Segment status lives in the pure {@link JobSegments}; when the decode pass
 * ends for any reason (done, error, unreadable source on a retry) every
 * segment still waiting without a chunk file is failed, so the job always
 * reaches done / partial / failed.
 *
 * The job lives in the app process and is independent of the Activity. It
 * deletes each segment file as soon as that segment resolves, keeps at most
 * three pending segment files on disk (decode blocks on the semaphore), and
 * retries a failed upload twice with backoff on IOException / 429 / 5xx.
 *
 * Logging rule: job id, segment index, HTTP status and timings only. Never the
 * key, the request body, the audio, or the transcript text.
 */
final class TranscribeJob {
    private static final String TAG = "PhoneClip";
    private static final ConcurrentHashMap<String, TranscribeJob> ACTIVE =
            new ConcurrentHashMap<>();
    private static final int MAX_PENDING_FILES = 3;
    private static final int MAX_ATTEMPTS = 3; // initial + 2 retries
    private static final long RETRY_BASE_MS = 800;

    interface Listener {
        void onProgress(TranscribeJob job);

        void onFinished(TranscribeJob job);
    }

    final String id;
    final String displayName;
    final String mime;
    final String mode;
    final String model;
    final String endpointHost;
    final Uri sourceUri;
    final long createdAt;

    private final Context app;
    private final String base;
    private final String key;
    private final String language;
    private final String prompt;
    private final SegmentTranscriber transcriber;
    private final File tempDir;
    private final AudioSegmenter.Plan plan;
    /** Guarded by {@link #lock}. */
    private final JobSegments segs = new JobSegments();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final Semaphore diskSlots = new Semaphore(MAX_PENDING_FILES);
    private final AtomicInteger pendingUploads = new AtomicInteger();

    private volatile String status = "running";
    private volatile String error;
    private volatile long durationMs;
    private volatile long decodedMs;
    private volatile long rateLimitUntilMs;
    private volatile boolean cancelled;
    private volatile boolean decodeDone;
    private Thread decodeThread;
    private ExecutorService uploads;
    private int segmentCursor;
    private long decodedSamples;
    private long lastTickAt;

    private TranscribeJob(Context app, String id, Uri uri, String displayName, String mime,
                          long createdAt, AudioSegmenter.Plan plan) {
        this.app = app;
        this.id = id;
        this.sourceUri = uri;
        this.displayName = displayName == null || displayName.isEmpty() ? "音频" : displayName;
        this.mime = mime == null ? "" : mime;
        this.createdAt = createdAt;
        this.base = Config.tBase(app);
        this.key = Config.tKey(app);
        this.mode = Config.tMode(app);
        this.model = Config.tModelFor(app, mode);
        this.language = Config.tLang(app);
        this.prompt = Config.tPrompt(app);
        this.endpointHost = TranscribeRequest.hostOf(
                TranscribeRequest.MODE_MAC_RELAY.equals(mode) ? Config.server(app) : base);
        this.transcriber = createTranscriber(mode, base, key, model, language,
                prompt, Config.server(app), Config.token(app));
        // A retry must re-cut with the plan the stored ranges came from.
        this.plan = plan != null ? plan : AudioSegmenter.planFor(mode);
        this.tempDir = new File(app.getCacheDir(), "transcribe/" + id);
    }

    private static SegmentTranscriber createTranscriber(String mode, String base, String key,
                                                        String model, String language,
                                                        String prompt, String macServer,
                                                        String macToken) {
        if (TranscribeRequest.MODE_CHAT_AUDIO.equals(mode)) {
            return new ChatAudioSegmentTranscriber(base, key, model);
        }
        if (TranscribeRequest.MODE_MAC_RELAY.equals(mode)) {
            return new MacRelaySegmentTranscriber(macServer, macToken, model, language, prompt);
        }
        return new TranscriptionsSegmentTranscriber(base, key, model, language, prompt);
    }

    static TranscribeJob start(Context ctx, Uri uri, String displayName, String mime,
                               ParcelFileDescriptor source) {
        Context app = ctx.getApplicationContext();
        if (!Config.transcribeConfigured(app)) {
            throw new IllegalStateException("未配置转写服务");
        }
        String id = newId();
        TranscribeJob job = new TranscribeJob(app, id, uri, displayName, mime,
                System.currentTimeMillis(), null);
        ACTIVE.put(id, job);
        job.persist();
        job.beginDecode(null, source);
        return job;
    }

    /** "重试失败段" after the Activity (or process) lost the live job. */
    static TranscribeJob retryStored(Context ctx, TranscriptStore.Record record) {
        Context app = ctx.getApplicationContext();
        if (!Config.transcribeConfigured(app)) {
            throw new IllegalStateException("未配置转写服务");
        }
        TranscribeJob job = new TranscribeJob(app, record.id, Uri.parse(record.sourceUri),
                record.displayName, record.mime, record.createdAt,
                AudioSegmenter.planFor(record.mode));
        Set<Integer> retry;
        synchronized (job.lock) {
            // failed segments, plus any a killed run left pending
            retry = job.segs.restore(record.segments);
        }
        if (retry.isEmpty()) throw new IllegalStateException("没有失败段");
        ACTIVE.put(job.id, job);
        job.persist();
        job.beginDecode(retry, null);
        return job;
    }

    static TranscribeJob find(String id) {
        return id == null ? null : ACTIVE.get(id);
    }

    // ---- public surface ----------------------------------------------------

    void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    String status() {
        return status;
    }

    String error() {
        return error;
    }

    long durationMs() {
        return Math.max(durationMs, decodedMs);
    }

    long decodedMs() {
        return decodedMs;
    }

    List<TranscriptFormat.Segment> snapshot() {
        synchronized (lock) {
            List<TranscriptFormat.Segment> out = new ArrayList<>(segs.size());
            for (JobSegments.Seg s : segs.all()) {
                out.add(new TranscriptFormat.Segment(s.i, s.startMs, s.endMs,
                        s.status, s.text, s.subs));
            }
            return out;
        }
    }

    int doneCount() {
        synchronized (lock) {
            return segs.count(JobSegments.DONE);
        }
    }

    int failedCount() {
        synchronized (lock) {
            return segs.count(JobSegments.FAILED);
        }
    }

    int segmentCount() {
        synchronized (lock) {
            return segs.size();
        }
    }

    boolean isFinished() {
        return "done".equals(status) || "partial".equals(status)
                || "failed".equals(status) || "cancelled".equals(status);
    }

    // ---- decode ------------------------------------------------------------

    private void beginDecode(Set<Integer> retryIndices, ParcelFileDescriptor sourceFd) {
        final Set<Integer> retry = retryIndices;
        final ParcelFileDescriptor provided = sourceFd;
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            synchronized (lock) {
                error = "无法创建临时目录";
            }
            closeQuietly(provided);
            endDecode();
            return;
        }
        uploads = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "transcribe-upload-" + id.substring(0, 4));
            t.setDaemon(true);
            return t;
        });
        decodeThread = new Thread(() -> {
            ParcelFileDescriptor source = provided;
            try {
                if (source == null) {
                    try {
                        source = app.getContentResolver().openFileDescriptor(sourceUri, "r");
                    } catch (Exception e) {
                        source = null;
                    }
                    if (source == null) {
                        // Share grant gone or process restarted: endDecode()
                        // fails every retried segment and finishes the job.
                        synchronized (lock) {
                            error = app.getString(R.string.transcribe_source_unreadable);
                        }
                        Log.w(TAG, "transcribe " + id + ": source unavailable");
                        return;
                    }
                }

                AudioSegmenter segmenter = new AudioSegmenter(plan,
                        (startSample, data, off, len) ->
                                onChunk(retry, startSample, data, off, len));
                try {
                    long decodedDuration = Pcm16kDecoder.decode(source,
                            (pcm, count) -> segmenter.feed(pcm, 0, count),
                            ms -> {
                                if (ms > 0) {
                                    durationMs = ms;
                                    notifyProgress();
                                }
                            });
                    segmenter.finish();
                    if (durationMs <= 0) durationMs = decodedDuration > 0
                            ? decodedDuration : decodedMs;
                    synchronized (lock) {
                        if (segs.size() == 0 && error == null) {
                            error = "没有可转写的音频";
                        }
                    }
                } catch (Aborted aborted) {
                    // cancel() owns the final state and cleanup
                } catch (Exception e) {
                    if (!cancelled) {
                        synchronized (lock) {
                            error = message(e);
                        }
                        Log.w(TAG, "transcribe " + id + ": decode failed: "
                                + e.getClass().getSimpleName());
                    }
                }
            } finally {
                closeQuietly(source);
                endDecode();
            }
        }, "transcribe-decode-" + id.substring(0, 4));
        decodeThread.setDaemon(true);
        decodeThread.start();
    }

    /**
     * The decode pass is over and no further chunk can appear. Every segment
     * still pending without a chunk file (unreadable source, decode error, a
     * retry range the decoder did not reproduce) is failed here, so the job
     * reaches a terminal status once the in-flight uploads resolve.
     */
    private void endDecode() {
        synchronized (lock) {
            if (!cancelled) {
                int stranded = segs.failStranded();
                if (stranded > 0 && error == null) {
                    error = app.getString(R.string.transcribe_retry_mismatch);
                }
            }
        }
        decodeDone = true;
        ExecutorService pool = uploads;
        if (pool != null) pool.shutdown();
        persist();
        notifyProgress();
        maybeFinish();
    }

    /** Segmenter sink: materializes one chunk file and hands it to an upload worker. */
    private void onChunk(Set<Integer> retry, long startSample, short[] data, int off,
                         int len) {
        if (cancelled) throw new Aborted();
        decodedSamples += len;
        decodedMs = decodedSamples * 1000L / AudioSegmenter.SAMPLE_RATE;
        tick();
        long startMs = startSample * 1000L / AudioSegmenter.SAMPLE_RATE;
        long endMs = (startSample + len) * 1000L / AudioSegmenter.SAMPLE_RATE;
        final int index;
        final JobSegments.Seg seg;
        synchronized (lock) {
            index = segmentCursor++;
            seg = retry == null ? segs.add(index, startMs, endMs)
                    : segs.retryTarget(retry, index, startMs, endMs);
        }
        if (seg == null) return;
        try {
            diskSlots.acquire();
        } catch (InterruptedException e) {
            throw new Aborted();
        }
        if (cancelled) {
            diskSlots.release();
            throw new Aborted();
        }
        synchronized (lock) {
            seg.slotHeld = true;
            pendingUploads.incrementAndGet();
        }
        boolean submitted = false;
        try {
            File file = writeChunk(index, data, off, len);
            if (file == null) {
                synchronized (lock) {
                    seg.status = JobSegments.FAILED;
                }
                persist();
                notifyProgress();
                return;
            }
            synchronized (lock) {
                seg.file = file;
            }
            uploads.submit(() -> uploadSegment(seg));
            submitted = true;
        } catch (RejectedExecutionException rejected) {
            if (cancelled) throw new Aborted();
            throw rejected;
        } finally {
            // Anything short of a submitted upload gives the disk slot back
            // (and deletes a written chunk) here, exactly once.
            if (!submitted) releaseSegment(seg);
        }
        persist();
        notifyProgress();
    }

    /**
     * Writes chunk {@code index}: AAC m4a when {@link ChunkFile#tryAac} says so
     * and the encoder succeeds, otherwise WAV. Returns null when even the WAV
     * cannot be written.
     */
    private File writeChunk(int index, short[] data, int off, int len) {
        if (ChunkFile.tryAac(mode, index)) {
            File m4a = new File(tempDir, ChunkFile.name(index, true));
            boolean ok = AacChunkEncoder.encode(data, off, len, m4a);
            if (cancelled) {
                //noinspection ResultOfMethodCallIgnored
                m4a.delete();
                throw new Aborted();
            }
            if (ChunkFile.useAac(mode, index, ok)) return m4a;
            Log.i(TAG, "transcribe " + id + " seg " + index + ": encoder fallback to wav");
        }
        File wav = new File(tempDir, ChunkFile.name(index, false));
        try {
            WavWriter.write(wav, data, off, len);
            return wav;
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            wav.delete();
            Log.w(TAG, "transcribe " + id + " seg " + index + ": wav write failed");
            return null;
        }
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd == null) return;
        try {
            pfd.close();
        } catch (IOException ignored) {
        }
    }

    // ---- upload ------------------------------------------------------------

    private void uploadSegment(JobSegments.Seg seg) {
        try {
            if (cancelled) return;
            long started = System.currentTimeMillis();
            VerboseJson.Result result = null;
            Exception last = null;
            int status = 0;
            int attempts = 0;
            while (true) {
                if (cancelled) return;
                try {
                    result = transcriber.transcribe(seg.file);
                    last = null;
                    break;
                } catch (Exception e) {
                    last = e;
                    status = codeOf(e);
                    if (cancelled) return;
                    if (status == 429) {
                        long delay = RetryAfter.delayMs(headersOf(e));
                        if (!seg.rateBudget.allow(delay)) break;
                        rateLimitUntilMs = Math.max(rateLimitUntilMs,
                                System.currentTimeMillis() + delay);
                        notifyProgress();
                        Log.i(TAG, "transcribe " + id + " seg " + seg.i
                                + ": rate limited, waiting " + delay + "ms");
                        try {
                            Thread.sleep(delay);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        notifyProgress();
                        continue; // 429 waits do not consume the x2 budget
                    }
                    if (!retryable(e) || attempts >= MAX_ATTEMPTS - 1) break;
                    attempts++;
                    try {
                        Thread.sleep(RETRY_BASE_MS << (attempts - 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
            if (cancelled) return;
            if (result != null) {
                List<TranscriptFormat.Sub> subs = VerboseJson.subSegments(
                        result, seg.startMs, seg.endMs);
                String text = joinText(subs);
                if (text.isEmpty()) {
                    text = result.text == null ? "" : result.text.trim();
                }
                synchronized (lock) {
                    seg.subs = subs;
                    seg.text = text;
                    seg.status = JobSegments.DONE;
                }
            } else {
                noteMacFailure(last);
                synchronized (lock) {
                    seg.status = JobSegments.FAILED;
                }
            }
            Log.i(TAG, "transcribe " + id + " seg " + seg.i + ": "
                    + (result != null ? "ok" : "failed " + (status > 0
                    ? "HTTP " + status : shortReason(last)))
                    + " in " + (System.currentTimeMillis() - started) + "ms");
            persist();
            notifyProgress();
        } finally {
            releaseSegment(seg);
            maybeFinish();
        }
    }

    /** Remaining 429 sleep for the UI, in ms; 0 when not rate limited. */
    long rateLimitRemainingMs() {
        return Math.max(0, rateLimitUntilMs - System.currentTimeMillis());
    }

    private static int codeOf(Exception e) {
        if (e instanceof TranscribeHttp.HttpStatus) {
            return ((TranscribeHttp.HttpStatus) e).code;
        }
        if (e instanceof Http.MacHttpError) {
            return ((Http.MacHttpError) e).code;
        }
        return 0;
    }

    private static Map<String, String> headersOf(Exception e) {
        if (e instanceof TranscribeHttp.HttpStatus) {
            return ((TranscribeHttp.HttpStatus) e).headers;
        }
        if (e instanceof Http.MacHttpError) {
            return ((Http.MacHttpError) e).headers;
        }
        return Collections.emptyMap();
    }

    private static String joinText(List<TranscriptFormat.Sub> subs) {
        StringBuilder b = new StringBuilder();
        for (TranscriptFormat.Sub sub : subs) {
            if (sub.text == null || sub.text.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            b.append(sub.text);
        }
        return b.toString();
    }

    /**
     * The Mac relay gets a human-readable reason: a connection-level failure is
     * retryable and says 「连不上 Mac」; an HTTP refusal carries its status only.
     * The response body is never used here (it may contain transcript text).
     */
    private void noteMacFailure(Exception e) {
        if (!TranscribeRequest.MODE_MAC_RELAY.equals(mode)) return;
        String message;
        if (e instanceof Http.MacHttpError) {
            message = "Mac 返回 HTTP " + ((Http.MacHttpError) e).code;
        } else if (e instanceof IOException) {
            message = "连不上 Mac";
        } else {
            return;
        }
        synchronized (lock) {
            if (error == null) error = message;
        }
    }

    private static boolean retryable(Exception e) {
        if (e instanceof TranscribeHttp.HttpStatus) {
            int code = ((TranscribeHttp.HttpStatus) e).code;
            return code == 429 || code >= 500;
        }
        if (e instanceof Http.MacHttpError) {
            int code = ((Http.MacHttpError) e).code;
            return code == 429 || code >= 500;
        }
        return e instanceof IOException;
    }

    /** Class name only: an exception message can quote the response body. */
    private static String shortReason(Exception e) {
        return e == null ? "unknown" : e.getClass().getSimpleName();
    }

    /** Deletes the segment file and returns its disk slot exactly once. */
    private void releaseSegment(JobSegments.Seg seg) {
        File file;
        synchronized (lock) {
            if (!seg.slotHeld) return;
            seg.slotHeld = false;
            file = seg.file;
            seg.file = null;
        }
        if (file != null) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
        diskSlots.release();
        pendingUploads.decrementAndGet();
    }

    // ---- lifecycle ---------------------------------------------------------

    void cancel() {
        synchronized (lock) {
            if (isFinished()) return;
            cancelled = true;
            status = "cancelled";
            Thread d = decodeThread;
            if (d != null) d.interrupt();
            ExecutorService pool = uploads;
            if (pool != null) pool.shutdownNow();
            for (JobSegments.Seg s : segs.all()) releaseSegment(s);
            persist();
        }
        deleteTempDir();
        notifyFinished();
        ACTIVE.remove(id);
    }

    /** Re-decode only the failed ranges (same segment indices), then re-upload. */
    boolean retryFailed() {
        Set<Integer> retry;
        synchronized (lock) {
            if (!"partial".equals(status) && !"failed".equals(status)) return false;
            retry = segs.resetForRetry();
            if (retry.isEmpty()) return false;
            status = "running";
            error = null;
            cancelled = false;
            decodeDone = false;
            decodedSamples = 0;
            decodedMs = 0;
            segmentCursor = 0;
            ACTIVE.put(id, this);
            persist();
        }
        notifyProgress();
        beginDecode(retry, null);
        return true;
    }

    private void maybeFinish() {
        boolean finished = false;
        synchronized (lock) {
            if (cancelled || isFinished()) return;
            String terminal = segs.terminalStatus(decodeDone, pendingUploads.get(),
                    error != null);
            if (terminal == null) return;
            status = terminal;
            persist();
            finished = true;
        }
        if (!finished) return;
        deleteTempDir();
        ACTIVE.remove(id);
        notifyFinished();
    }

    private void persist() {
        try {
            TranscriptStore.Record record = new TranscriptStore.Record();
            record.id = id;
            record.displayName = displayName;
            record.sourceUri = sourceUri.toString();
            record.mime = mime;
            record.createdAt = createdAt;
            record.durationMs = durationMs();
            record.status = status;
            record.mode = mode;
            record.model = model;
            record.endpointHost = endpointHost;
            synchronized (lock) {
                for (JobSegments.Seg s : segs.all()) {
                    record.segments.add(new TranscriptFormat.Segment(
                            s.i, s.startMs, s.endMs, s.status, s.text, s.subs));
                }
            }
            TranscriptStore.save(app, record);
        } catch (Exception e) {
            Log.w(TAG, "transcribe " + id + ": checkpoint failed: "
                    + e.getClass().getSimpleName());
        }
    }

    private void deleteTempDir() {
        File[] files = tempDir.listFiles();
        if (files != null) {
            for (File f : files) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        //noinspection ResultOfMethodCallIgnored
        tempDir.delete();
    }

    private void tick() {
        long now = System.currentTimeMillis();
        if (now - lastTickAt < 500) return;
        lastTickAt = now;
        notifyProgress();
    }

    private void notifyProgress() {
        main.post(() -> {
            for (Listener l : listeners) l.onProgress(this);
        });
    }

    private void notifyFinished() {
        main.post(() -> {
            for (Listener l : listeners) l.onFinished(this);
        });
    }

    private static String newId() {
        long stamp = System.currentTimeMillis();
        String rand = Long.toHexString(java.util.concurrent.ThreadLocalRandom.current()
                .nextLong() & 0xffffffL);
        while (rand.length() < 6) rand = "0" + rand;
        return Long.toString(stamp, 36) + "-" + rand;
    }

    private static String message(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    /**
     * Deletes cacheDir/transcribe/* trees older than 24 h. Called from the app
     * service at startup, off the main thread; active jobs touch their dir.
     */
    static void pruneOrphans(Context ctx) {
        File root = new File(ctx.getCacheDir(), "transcribe");
        File[] children = root.listFiles();
        if (children == null) return;
        long cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
        for (File child : children) {
            if (child.lastModified() >= cutoff) continue;
            deleteTree(child);
        }
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    /** Unwinds the decoder when the job is cancelled from another thread. */
    private static final class Aborted extends RuntimeException {
    }
}
