package ai.onezion.phoneclip;

import android.content.Context;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Process-wide facade: serialized generation, bounded queue, timeouts, idle unload. */
final class Inference {
    static final long LOAD_TIMEOUT_MS = 90_000;
    static final long GEN_TIMEOUT_MS = 60_000;
    static final long IDLE_MS = 10 * 60_000;
    static final int QUEUE = 2;

    static final class Request {
        final String text;
        final byte[] image;
        final String imageMime;
        final byte[] audioWav;
        final int maxTokens;
        final float temperature;

        private Request(Builder b) {
            this.text = b.text;
            this.image = b.image;
            this.imageMime = b.imageMime;
            this.audioWav = b.audioWav;
            this.maxTokens = b.maxTokens;
            this.temperature = b.temperature;
        }

        static final class Builder {
            private String text = "";
            private byte[] image;
            private String imageMime = "image/jpeg";
            private byte[] audioWav;
            private int maxTokens = 256;
            private float temperature = 0.2f;

            Builder text(String value) { this.text = value == null ? "" : value; return this; }

            Builder image(byte[] bytes) { return image(bytes, "image/jpeg"); }

            Builder image(byte[] bytes, String mime) {
                this.image = bytes;
                this.imageMime = mime == null ? "image/jpeg" : mime;
                return this;
            }

            Builder imageJpeg(byte[] bytes) { return image(bytes, "image/jpeg"); }

            Builder audioWav(byte[] bytes) { this.audioWav = bytes; return this; }

            Builder maxTokens(int value) { this.maxTokens = value; return this; }

            Builder temperature(float value) { this.temperature = value; return this; }

            Request build() { return new Request(this); }
        }
    }

    static final class Result {
        final String text;
        final String finishReason;
        final int promptTokens;
        final int completionTokens;
        final long elapsedMs;
        final String backend;
        final String modelId;

        Result(String text, String finishReason, long elapsedMs, String backend, String modelId) {
            this.text = text;
            this.finishReason = finishReason;
            this.promptTokens = 0;
            this.completionTokens = 0;
            this.elapsedMs = elapsedMs;
            this.backend = backend;
            this.modelId = modelId;
        }
    }

    static final class InferenceException extends Exception {
        final int status;
        final String code;

        InferenceException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    private static volatile Inference instance;

    static Inference get(Context c) {
        if (instance == null) {
            synchronized (Inference.class) {
                if (instance == null) {
                    File dir = c.getExternalFilesDir("models");
                    ModelEntry e = ModelCatalog.S1;
                    instance = new Inference(
                            new LitertLmBackend(new File(dir, e.fileName), Config.inferGpu(c)), e);
                }
            }
        }
        return instance;
    }

    static Inference forTest(ModelBackend backend, ModelEntry entry) {
        return new Inference(backend, entry);
    }

    private final ModelBackend backend;
    private final ModelEntry entry;
    private final Object lock = new Object();
    private final Semaphore slots = new Semaphore(QUEUE + 1); // 1 running + QUEUE waiting
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "infer");
        t.setDaemon(true);
        return t;
    });

    private InferenceStatus.State state = InferenceStatus.State.UNLOADED;
    private String reason = "";
    private String backendName = "";
    /**
     * Immutable view for status(). The load path holds {@link #lock} across a
     * blocking Future.get(), so status() must never take that lock: the UI calls
     * it on the main thread. Every state transition publishes a fresh snapshot
     * while already holding the lock.
     */
    private volatile InferenceStatus snapshot;
    private long lastUsedMs = System.currentTimeMillis();
    private long idleMs = IDLE_MS;
    private long loadTimeoutMs = LOAD_TIMEOUT_MS;
    private long genTimeoutMs = GEN_TIMEOUT_MS;
    private Future<?> current;
    private boolean pendingUnload;
    /** A timed-out native call may still be running; block new work until it returns. */
    private boolean abandoned;

    private Inference(ModelBackend backend, ModelEntry entry) {
        this.backend = backend;
        this.entry = entry;
        publishLocked();
    }

    /** Caller must hold {@link #lock} (or be the constructor). */
    private void publishLocked() {
        snapshot = new InferenceStatus(state, entry.id, backendName, reason);
    }

    InferenceStatus status() {
        return snapshot;
    }

    int availableSlots() { return slots.availablePermits(); }

    void setTimeoutsForTest(long loadMs, long genMs) {
        synchronized (lock) {
            this.loadTimeoutMs = loadMs;
            this.genTimeoutMs = genMs;
        }
    }

    void setIdleMillisForTest(long ms) {
        synchronized (lock) { this.idleMs = ms; }
    }

    Result generate(Request r) throws InferenceException {
        if (r == null || r.text == null || r.text.trim().isEmpty()) {
            throw new InferenceException(400, "invalid_request", "请求为空");
        }
        if (!slots.tryAcquire()) {
            throw new InferenceException(429, "queue_full", "推理队列已满");
        }
        try {
            final CountDownLatch started = new CountDownLatch(1);
            final Future<ModelBackend.Out> f;
            synchronized (lock) {
                if (abandoned) {
                    if (current != null && !current.isDone()) {
                        // A timed-out native call is still running; a second call must
                        // not be submitted to the same engine.
                        throw new InferenceException(503, "engine_busy", "推理引擎忙");
                    }
                    safeUnloadLocked();
                }
                if (state == InferenceStatus.State.FAILED) {
                    safeUnloadLocked();
                }
                if (state == InferenceStatus.State.UNLOADED) {
                    loadLocked();
                }
                state = InferenceStatus.State.BUSY;
                publishLocked();
                f = worker.submit(() -> {
                    started.countDown();
                    return backend.generate(r);
                });
                current = f;
            }

            // The generation timeout measures execution, not time queued behind
            // earlier requests: a waiter must never cancel someone else's call.
            try {
                if (!started.await(genTimeoutMs * (QUEUE + 1L), TimeUnit.MILLISECONDS)) {
                    f.cancel(false);
                    throw new InferenceException(504, "queue_timeout", "排队超时");
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new InferenceException(503, "engine_busy", "请求被中断");
            }
            long startedMs = System.currentTimeMillis();
            try {
                ModelBackend.Out out = f.get(genTimeoutMs, TimeUnit.MILLISECONDS);
                long elapsed = System.currentTimeMillis() - startedMs;
                synchronized (lock) {
                    state = InferenceStatus.State.READY;
                    lastUsedMs = System.currentTimeMillis();
                    String name = backendName;
                    publishLocked();
                    if (pendingUnload) safeUnloadLocked();
                    return new Result(out.text, out.finishReason, elapsed, name, entry.id);
                }
            } catch (TimeoutException te) {
                backend.cancel();
                synchronized (lock) {
                    if (f.isDone()) {
                        safeUnloadLocked();
                    } else {
                        abandoned = true;
                    }
                    state = InferenceStatus.State.FAILED;
                    reason = "生成超时";
                    publishLocked();
                }
                throw new InferenceException(504, "generation_timeout", "生成超时");
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                synchronized (lock) {
                    safeUnloadLocked();
                    state = InferenceStatus.State.FAILED;
                    reason = shortReason(cause);
                    publishLocked();
                }
                throw new InferenceException(503, "engine_busy", "推理引擎异常，已卸载");
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new InferenceException(503, "engine_busy", "请求被中断");
            }
        } finally {
            slots.release();
        }
    }

    private void loadLocked() throws InferenceException {
        state = InferenceStatus.State.LOADING;
        reason = "";
        // Publish before blocking on the load: status() is lock-free and the UI
        // must see LOADING for the whole (possibly 90 s) load.
        publishLocked();
        Future<?> f = worker.submit(() -> {
            backend.load(entry);
            return null;
        });
        current = f;
        try {
            f.get(loadTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            state = InferenceStatus.State.FAILED;
            reason = "加载超时";
            publishLocked();
            throw new InferenceException(503, "model_load_failed", "模型加载失败");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            try { backend.unload(); } catch (Throwable ignored) {}
            state = InferenceStatus.State.FAILED;
            reason = shortReason(cause);
            String code = cause instanceof FileNotFoundException
                    ? "model_not_found" : "model_load_failed";
            publishLocked();
            throw new InferenceException(503, code, "模型加载失败");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            state = InferenceStatus.State.FAILED;
            reason = "加载中断";
            publishLocked();
            throw new InferenceException(503, "model_load_failed", "模型加载失败");
        }
        backendName = backend.name();
        state = InferenceStatus.State.READY;
        lastUsedMs = System.currentTimeMillis();
        publishLocked();
    }

    void unload() {
        synchronized (lock) {
            if (current != null && !current.isDone()) {
                pendingUnload = true;
                return;
            }
            safeUnloadLocked();
        }
    }

    void checkIdle(long nowMs) {
        synchronized (lock) {
            if (abandoned) {
                if (current == null || current.isDone()) safeUnloadLocked();
                return;
            }
            if (state == InferenceStatus.State.READY
                    && nowMs - lastUsedMs >= idleMs
                    && (current == null || current.isDone())) {
                safeUnloadLocked();
            }
        }
    }

    private void safeUnloadLocked() {
        try { backend.unload(); } catch (Throwable ignored) {}
        state = InferenceStatus.State.UNLOADED;
        backendName = "";
        reason = "";
        pendingUnload = false;
        abandoned = false;
        publishLocked();
    }

    private static String shortReason(Throwable t) {
        if (t == null) return "未知错误";
        String s = t.getClass().getSimpleName();
        return s.length() > 40 ? s.substring(0, 40) : s;
    }
}
