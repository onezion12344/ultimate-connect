package ai.onezion.phoneclip;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Host-facing facade for the screen-time plugin. The host (ClipService,
 * LocalApi, MainActivity) only touches this class; the collector, store and
 * OCR implementation stay behind it, so the same module can later be packaged
 * as a satellite app without moving host code.
 */
final class ScreenTimePlugin {
    /**
     * Owner-only personal PoC build. Content means whole-display screenshots +
     * local OCR. This is NOT a release: success does not prove window ownership
     * and a normal frame may contain notifications, overlays, passwords or OTPs.
     * Kept behind a versioned screenshot consent (default 0); legacy
     * stContent/stFrames cannot arm it. See the feasibility report before any
     * release claim.
     */
    static final boolean CONTENT_SHIPPED = true;

    private static final Object INIT = new Object();
    private static final Object HASH = new Object();
    private static final Object WRITE = new Object();
    private static final Object LOAD = new Object();
    private static final long CACHE_TTL_MS = 15_000L;
    private static final ScreenTimeGate GATE = new ScreenTimeGate();
    private static Context app;
    private static ScreenTimeStore store;
    private static ExecutorService io;
    private static long lastHash;
    private static String lastHashPkg = "";
    private static long lastPruneMs;
    private static long frameBytes = -1;
    private static Report cache;
    private static String cacheKey = "";
    private static long cacheAt;
    private static final Map<String, String> LABELS = new HashMap<>();

    private ScreenTimePlugin() {}

    static void init(Context c) {
        if (c == null) return;
        synchronized (INIT) {
            if (app != null) return;
            app = c.getApplicationContext();
            store = new ScreenTimeStore(app);
            io = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "screentime");
                t.setDaemon(true);
                return t;
            });
        }
    }

    static boolean tracking(Context c) {
        return Config.stOn(c);
    }

    static long generation() {
        return GATE.generation();
    }

    interface ClearCallback {
        /** Runs on the main thread after the delete finishes. */
        void done(boolean ok, long generation);
    }

    /** Live consent for every content write: shipped, master on, versioned
     *  screenshot consent, and the accessibility service still enabled. Legacy
     *  stContent/stFrames are ignored by ScreenTimeConsent. */
    private static boolean contentConsent(Context c) {
        return CONTENT_SHIPPED && Config.stOn(c) && Config.stContent(c)
                && ScreenTimeConsent.contentArmed(CONTENT_SHIPPED,
                        Config.stShotConsent(c), ScreenTimeConsent.SHOT_VERSION)
                && Devices.accessibilityEnabled(c);
    }

    private static boolean frameConsent(Context c) {
        return contentConsent(c);
    }

    private static boolean ocrConsent(Context c) {
        return ScreenTimeConsent.ocrArmed(frameConsent(c), Config.stOcr(c));
    }

    static void event(Context c, String kind, String pkg, String title, String text) {
        if (!contentConsent(c)) return;
        init(c);
        final Context ctx = app;
        final long gen = GATE.generation();
        final ScreenTimeLogic.Ev e = new ScreenTimeLogic.Ev(
                System.currentTimeMillis(), kind, pkg, title, text);
        io.execute(() -> {
            // Re-check at write time: a pause/revoke between enqueue and this
            // task must not leave a row behind.
            if (!GATE.valid(gen, contentConsent(ctx))) return;
            try {
                store.addEvent(e);
            } catch (Throwable ignored) {}
        });
    }

    /**
     * Store one frame. The bitmap is owned by this method and recycled.
     * Identical consecutive frames for the same app are dropped (screenpipe's
     * "capture when something changed" rule). OCR runs only when the window
     * tree was sparse, so most frames cost a JPEG write, not an ML pass.
     */
    static void frame(Context c, Bitmap src, String pkg, String title) {
        if (src == null) return;
        if (!frameConsent(c)) {
            src.recycle();
            return;
        }
        init(c);
        final Context ctx = app;
        final long gen = GATE.generation();
        final long ts = System.currentTimeMillis();
        final String p = pkg == null ? "" : pkg;
        final String t = title == null ? "" : title;
        io.execute(() -> {
            Bitmap small = null;
            File file = null;
            boolean saved = false;
            try {
                if (!GATE.valid(gen, frameConsent(ctx))) {
                    src.recycle();
                    return;
                }
                small = scale(src, 540);
                src.recycle();
                if (small == null) return;
                long hash = dHash(small);
                synchronized (HASH) {
                    if (p.equals(lastHashPkg) && Long.bitCount(hash ^ lastHash) <= 2) {
                        small.recycle();
                        return;
                    }
                    lastHash = hash;
                    lastHashPkg = p;
                }
                if (!GATE.valid(gen, frameConsent(ctx)) || !budgetAllows(ctx)) {
                    small.recycle();
                    return;
                }
                file = frameFile(ctx, ts);
                saved = saveJpeg(small, file);
                if (saved) {
                    synchronized (HASH) {
                        frameBytes += file.length();
                    }
                }
                // Pause/revoke/clear may have happened while the JPEG was
                // being written. Delete the plugin-owned artifact and stop.
                if (!GATE.valid(gen, frameConsent(ctx))) {
                    if (saved) file.delete();
                    small.recycle();
                    return;
                }
                // PoC OCR: only on a frame that takeScreenshot() accepted.
                final Bitmap keep = small;
                final File savedFile = file;
                final boolean savedFinal = saved;
                final long hashFinal = hash;
                if (ocrConsent(ctx)) {
                    ScreenTimeOcr.recognize(keep, text -> {
                        try {
                            synchronized (WRITE) {
                                if (!GATE.valid(gen, ocrConsent(ctx))) {
                                    if (savedFinal) savedFile.delete();
                                    return;
                                }
                                store.addFrame(ts, p, t,
                                        savedFinal ? savedFile.getAbsolutePath() : "",
                                        text, hashFinal);
                            }
                        } finally {
                            keep.recycle();
                        }
                    });
                } else {
                    synchronized (WRITE) {
                        if (!GATE.valid(gen, frameConsent(ctx))) {
                            if (saved) savedFile.delete();
                            keep.recycle();
                            return;
                        }
                        store.addFrame(ts, p, t,
                                saved ? savedFile.getAbsolutePath() : "", "", hash);
                    }
                    keep.recycle();
                }
                pruneIfDue(ctx);
            } catch (Throwable e) {
                if (small != null && !small.isRecycled()) small.recycle();
                if (!src.isRecycled()) src.recycle();
                if (saved && file != null) file.delete();
            }
        });
    }

    static void prune(Context c) {
        // Metadata-only v1 has no plugin-owned content to maintain. Do not
        // scan or read legacy experimental frames; explicit clear() handles
        // those, and upgrades never auto-delete them.
        if (!CONTENT_SHIPPED) return;
        init(c);
        final Context ctx = app;
        io.execute(() -> doPrune(ctx));
    }

    static void clear(Context c, ClearCallback cb) {
        init(c);
        final Context ctx = app;
        io.execute(() -> {
            boolean ok = false;
            long gen;
            synchronized (WRITE) {
                // Invalidate first: queued events/frames and any late callback
                // now fail their generation check and cannot resurrect content.
                GATE.invalidate();
                gen = GATE.generation();
                try {
                    ok = store.clearDurable();
                    File frames = new File(ctx.getFilesDir(), "screentime/frames");
                    deleteTree(frames);
                    File[] left = frames.listFiles();
                    ok = ok && (left == null || left.length == 0);
                    frameBytes = 0;
                } catch (Throwable t) {
                    ok = false;
                }
            }
            invalidateCache();
            final boolean done = ok;
            final long g = gen;
            if (cb != null) {
                new Handler(Looper.getMainLooper()).post(() -> cb.done(done, g));
            }
        });
    }

    private static boolean budgetAllows(Context c) {
        long cap = Config.stBudgetMb(c) * 1024L * 1024L;
        synchronized (HASH) {
            if (frameBytes < 0) {
                frameBytes = dirBytes(new File(c.getFilesDir(), "screentime/frames"));
            }
            return frameBytes < cap;
        }
    }

    private static void pruneIfDue(Context c) {
        long now = System.currentTimeMillis();
        synchronized (HASH) {
            if (now - lastPruneMs < 6L * 3_600_000L) return;
            lastPruneMs = now;
        }
        doPrune(c);
    }

    private static void doPrune(Context c) {
        if (!CONTENT_SHIPPED) return;
        long now = System.currentTimeMillis();
        long eventsBefore = now - 30L * 24 * 3_600_000L;
        long textBefore = now - 7L * 24 * 3_600_000L;
        long framesBefore = now - Config.stRetention(c) * 24L * 3_600_000L;
        synchronized (WRITE) {
            try {
                store.pruneText(textBefore);
                store.prune(eventsBefore, framesBefore);
            } catch (Throwable ignored) {}
            File base = new File(c.getFilesDir(), "screentime/frames");
            File[] dirs = base.listFiles();
            if (dirs != null) {
                for (File dir : dirs) {
                    if (!dir.isDirectory()) continue;
                    File[] files = dir.listFiles();
                    if (files == null) continue;
                    for (File f : files) {
                        if (f.isFile() && f.lastModified() < framesBefore) f.delete();
                    }
                    File[] rest = dir.listFiles();
                    if (rest != null && rest.length == 0) dir.delete();
                }
            }
            // Absolute byte cap: drop the oldest frame rows and files. Rows whose
            // file is already gone are removed here too.
            List<ScreenTimeStore.Frame> frames = store.framesForPrune(now);
            long[] sizes = new long[frames.size()];
            long total = 0;
            for (int i = 0; i < frames.size(); i++) {
                ScreenTimeStore.Frame f = frames.get(i);
                File file = f.path.isEmpty() ? null : new File(f.path);
                sizes[i] = file != null && file.isFile() ? file.length() : 0;
                total += sizes[i];
            }
            int drop = ScreenTimeLogic.dropOldest(
                    sizes, Config.stBudgetMb(c) * 1024L * 1024L);
            for (int i = 0; i < frames.size(); i++) {
                ScreenTimeStore.Frame f = frames.get(i);
                boolean missing = !f.path.isEmpty() && !new File(f.path).isFile();
                if (i < drop || missing) {
                    if (!f.path.isEmpty()) new File(f.path).delete();
                    store.deleteFrame(f.id);
                    total -= sizes[i];
                }
            }
            frameBytes = Math.max(0, total);
        }
    }

    private static long dirBytes(File f) {
        if (f == null) return 0;
        if (f.isFile()) return f.length();
        long total = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) total += dirBytes(k);
        return total;
    }

    // ---- reads --------------------------------------------------------------

    static final class Report {
        String date = "";
        long dayStart;
        long dayEnd;
        long generatedAt;
        boolean tracking;
        boolean content;
        boolean usageAccess;
        boolean accessibility;
        boolean frames;
        boolean ocr;
        int eventCount;
        int frameCount;
        ScreenTimeLogic.Day day;
        List<ScreenTimeLogic.AppTotal> apps = new ArrayList<>();
    }

    static void invalidateCache() {
        synchronized (LOAD) {
            cache = null;
            cacheKey = "";
            cacheAt = 0;
        }
    }

    /**
     * Cached read of one day. UI refreshes used to replay UsageStats and the
     * timeline on every tab switch / onResume; a 15 s single-flight cache makes
     * repeated calls cheap, and the master-off path returns before touching
     * UsageStats or SQLite at all.
     */
    static Report load(Context c, String date) {
        init(c);
        String key = date == null || date.trim().isEmpty()
                ? ScreenTimeLogic.today() : date.trim();
        String sig = key + "|" + Config.stOn(c) + "|" + Config.stContent(c)
                + "|" + Config.stOcr(c) + "|" + Config.stInterval(c);
        synchronized (LOAD) {
            long now = System.currentTimeMillis();
            if (cache != null && sig.equals(cacheKey) && now - cacheAt < CACHE_TTL_MS) {
                return cache;
            }
            long t0 = android.os.SystemClock.elapsedRealtime();
            Report r = buildReport(c, key);
            cache = r;
            cacheKey = sig;
            cacheAt = now;
            if (Config.stOn(c)) {
                android.util.Log.i("PhoneClip", "screentime load " + key + " "
                        + (android.os.SystemClock.elapsedRealtime() - t0) + "ms events="
                        + r.eventCount + " frames=" + r.frameCount);
            }
            return r;
        }
    }

    private static Report buildReport(Context c, String key) {
        long start = ScreenTimeLogic.startOf(key);
        long end = Math.min(ScreenTimeLogic.nextDayStart(start),
                System.currentTimeMillis() + 60_000L);
        if (end <= start) end = start + 1;

        Report r = new Report();
        r.date = key;
        r.dayStart = start;
        r.dayEnd = end;
        r.generatedAt = System.currentTimeMillis();
        r.tracking = Config.stOn(c);
        boolean shotArmed = CONTENT_SHIPPED
                && Config.stShotConsent(c) >= ScreenTimeConsent.SHOT_VERSION;
        r.content = shotArmed;
        r.usageAccess = ScreenTimeUsage.hasAccess(c);
        r.accessibility = shotArmed && Devices.accessibilityEnabled(c);
        r.frames = shotArmed;
        r.ocr = shotArmed && Config.stOcr(c);

        if (!Config.stOn(c)) {
            r.day = new ScreenTimeLogic.Day();
            r.apps = new ArrayList<>();
            return r;
        }

        boolean contentOn = contentConsent(c);
        List<ScreenTimeLogic.Ev> events = contentOn
                ? store.events(start - 6L * 3_600_000L, end)
                : Collections.emptyList();
        List<ScreenTimeStore.Frame> frames = contentOn
                ? store.frames(start - 6L * 3_600_000L, end)
                : Collections.emptyList();
        for (ScreenTimeStore.Frame f : frames) {
            // The screenshot already passed the secure-window gate before this
            // row existed; OCR text is the only content we carry forward.
            events.add(new ScreenTimeLogic.Ev(f.ts, "frame", f.pkg, f.title, f.ocr));
        }
        ScreenTimeLogic.Usage usage = ScreenTimeUsage.collect(c, start, end);
        Map<String, String> labels = labelsFor(c, events, usage);
        ScreenTimeLogic.Day day = ScreenTimeLogic.build(events, usage, start, end, labels);
        r.eventCount = events.size();
        r.frameCount = frames.size();
        r.day = day;
        r.apps = ScreenTimeLogic.appTotals(day, labels, 12);
        return r;
    }

    // ---- image helpers ------------------------------------------------------

    private static Bitmap scale(Bitmap src, int maxHeight) {
        try {
            int h = src.getHeight();
            int w = src.getWidth();
            if (h <= 0 || w <= 0) return null;
            if (h <= maxHeight) return src.copy(Bitmap.Config.ARGB_8888, false);
            int nh = maxHeight;
            int nw = Math.max(1, (int) ((long) w * maxHeight / h));
            return Bitmap.createScaledBitmap(src, nw, nh, true);
        } catch (Throwable e) {
            return null;
        }
    }

    private static long dHash(Bitmap bmp) {
        Bitmap small = Bitmap.createScaledBitmap(bmp, 9, 8, true);
        int[] px = new int[9 * 8];
        small.getPixels(px, 0, 9, 0, 0, 9, 8);
        if (small != bmp) small.recycle();
        long hash = 0;
        int bit = 0;
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                int a = gray(px[y * 9 + x]);
                int b = gray(px[y * 9 + x + 1]);
                if (a > b) hash |= 1L << bit;
                bit++;
            }
        }
        return hash;
    }

    private static int gray(int argb) {
        return (Color.red(argb) * 299 + Color.green(argb) * 587
                + Color.blue(argb) * 114) / 1000;
    }

    private static File frameFile(Context c, long ts) {
        File dir = new File(c.getFilesDir(),
                "screentime/frames/" + ScreenTimeLogic.dayKey(ts));
        if (!dir.exists() && !dir.mkdirs()) return new File(dir, ts + ".jpg");
        return new File(dir, ts + ".jpg");
    }

    private static boolean saveJpeg(Bitmap bmp, File file) {
        try (FileOutputStream out = new FileOutputStream(file)) {
            return bmp.compress(Bitmap.CompressFormat.JPEG, 55, out);
        } catch (Throwable e) {
            return false;
        }
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    // ---- labels -------------------------------------------------------------

    private static Map<String, String> labelsFor(Context c, List<ScreenTimeLogic.Ev> events,
                                                  ScreenTimeLogic.Usage usage) {
        Set<String> pkgs = new HashSet<>();
        for (ScreenTimeLogic.Ev e : events) if (!e.pkg.isEmpty()) pkgs.add(e.pkg);
        pkgs.addAll(usage.appMs.keySet());
        Map<String, String> out = new HashMap<>();
        PackageManager pm = c.getPackageManager();
        synchronized (LABELS) {
            for (String pkg : pkgs) {
                String cached = LABELS.get(pkg);
                if (cached != null) {
                    out.put(pkg, cached);
                    continue;
                }
                String label = "";
                try {
                    ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                    CharSequence cs = pm.getApplicationLabel(ai);
                    if (cs != null) label = cs.toString().trim();
                } catch (Throwable ignored) {}
                if (!label.isEmpty()) {
                    LABELS.put(pkg, label);
                    out.put(pkg, label);
                }
            }
        }
        return out;
    }
}
