package ai.onezion.phoneclip;

import java.io.FileNotFoundException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Regression: Inference.status() must never block behind a model load.
 *
 * MainActivity calls status() on the main thread. loadLocked() holds the
 * Inference monitor across a blocking Future.get(loadTimeoutMs), so a
 * synchronized status() turns a slow model load into a frozen UI thread.
 * status() must return an immutable snapshot instead.
 */
public class InferenceStatusFreezeTest {
    static int pass, fail;

    static void check(String name, boolean ok) {
        (ok ? System.out : System.err).println((ok ? "PASS  " : "FAIL  ") + name);
        if (ok) pass++; else fail++;
    }

    static void eq(String name, Object got, Object want) {
        check(name + " (got " + got + ", want " + want + ")",
                got == null ? want == null : got.equals(want));
    }

    /** 500 ms is far below the 90 s production load timeout; a healthy status()
     *  returns in microseconds. */
    static final long PROMPT_MS = 500;

    static final class LatchBackend implements ModelBackend {
        final CountDownLatch loadEntered = new CountDownLatch(1);
        final CountDownLatch releaseLoad = new CountDownLatch(1);
        volatile Throwable loadError;
        volatile boolean unloaded;

        @Override public void load(ModelEntry entry) throws Exception {
            loadEntered.countDown();
            if (!releaseLoad.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test latch was never released");
            }
            if (loadError instanceof Exception) throw (Exception) loadError;
            if (loadError instanceof Error) throw (Error) loadError;
        }

        @Override public Out generate(Inference.Request r) {
            return new Out("fake-answer", "stop");
        }

        @Override public void unload() { unloaded = true; }
        @Override public String name() { return "cpu"; }
        @Override public String runtime() { return "litertlm"; }
    }

    static Inference.Request req(String text) {
        return new Inference.Request.Builder().text(text).maxTokens(8).build();
    }

    public static void main(String[] args) throws Exception {
        statusWhileLoadIsBlocked();
        failedLoadPublishesTerminalState();
        System.out.println("RESULT: " + pass + " passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }

    static void statusWhileLoadIsBlocked() throws Exception {
        LatchBackend backend = new LatchBackend();
        Inference inf = Inference.forTest(backend, ModelCatalog.S1);
        inf.setTimeoutsForTest(15_000, 15_000);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> loader = pool.submit(() -> {
                try {
                    inf.generate(req("load"));
                } catch (Inference.InferenceException ignored) {
                }
            });
            check("fake backend entered load", backend.loadEntered.await(2, TimeUnit.SECONDS));

            // The loader now holds the Inference monitor inside loadLocked()'s
            // Future.get(); a correct status() must not wait for it.
            Future<InferenceStatus> statusCall = pool.submit(inf::status);
            InferenceStatus duringLoad = null;
            long t0 = System.nanoTime();
            try {
                duringLoad = statusCall.get(PROMPT_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException blocked) {
                // RED: synchronized status() is waiting on the load monitor.
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            check("status() returns while load is blocked (" + elapsedMs + " ms)",
                    duringLoad != null);
            eq("state during load", duringLoad == null ? null : duringLoad.state,
                    InferenceStatus.State.LOADING);

            backend.releaseLoad.countDown();
            loader.get(10, TimeUnit.SECONDS);
            if (duringLoad == null) {
                // Drain the blocked call so the pool shuts down cleanly.
                statusCall.get(10, TimeUnit.SECONDS);
            }

            InferenceStatus ready = inf.status();
            eq("state after load", ready.state, InferenceStatus.State.READY);
            eq("backend after load", ready.backend, "cpu");
            eq("ready label", ready.label(), "已加载 · CPU · :8765");
            check("ready is loaded", ready.loaded());

            inf.unload();
            eq("state after unload", inf.status().state, InferenceStatus.State.UNLOADED);
            check("backend unloaded", backend.unloaded);
        } finally {
            backend.releaseLoad.countDown();
            pool.shutdownNow();
        }
    }

    static void failedLoadPublishesTerminalState() throws Exception {
        LatchBackend missing = new LatchBackend();
        missing.loadError = new FileNotFoundException("missing model");
        missing.releaseLoad.countDown();
        Inference inf = Inference.forTest(missing, ModelCatalog.S1);
        inf.setTimeoutsForTest(5_000, 5_000);

        try {
            inf.generate(req("x"));
            check("missing model throws", false);
        } catch (Inference.InferenceException e) {
            check("missing model 503/model_not_found",
                    e.status == 503 && "model_not_found".equals(e.code));
        }

        InferenceStatus failed = inf.status();
        eq("state after failed load", failed.state, InferenceStatus.State.FAILED);
        eq("failed reason", failed.reason, "FileNotFoundException");
        check("failed is not loaded", !failed.loaded());
    }
}
