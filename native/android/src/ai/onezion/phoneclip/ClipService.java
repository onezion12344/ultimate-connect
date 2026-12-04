package ai.onezion.phoneclip;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

public class ClipService extends Service {
    private static final String TAG = "PhoneClip";
    private static final String CHANNEL = "bridge";
    private static final int NOTIF_ID = 47;

    private HandlerThread thread;
    private Handler bg;
    private ClipboardManager clipboard;
    private ContentObserver photoObserver;

    private long lastRev = -1;
    private String lastSentHash = "";
    private long lastPhotoEvent;
    private long lastClipStamp;
    private int photoRetries;

    private volatile boolean running = true;
    private Thread pollThread;
    private LocalApi localApi;
    private McpHandler mcpHandler;

    // ---- poll self-healing (2026-12-02 CLOSE_WAIT stall) --------------------
    /** Set when a poll attempt starts and again on every success/exception. */
    private volatile long lastPollProgressMs;
    /** The live long-poll connection, so watchdogs can abort it from outside. */
    private final Http.ConnRef pollConnRef = new Http.ConnRef();
    private static final long POLL_DEADLINE_SLACK_MS = 30_000;
    private static final long WATCHDOG_INTERVAL_MS = 60_000;
    private static final long POLL_STALL_LIMIT_MS = 6 * 60_000;
    /** Dedupes transition logs so a wedged loop does not spam logcat every 3 s. */
    private volatile boolean pollWasFailing;

    // ---- owner presence -----------------------------------------------------

    /**
     * Immediate heartbeat after a sampled presence change. Runs on the service
     * background looper, never on the main thread.
     *
     * There is deliberately no SCREEN_ON / SCREEN_OFF / USER_PRESENT receiver:
     * on ColorOS a frozen process (Hans freezer) still receives those
     * broadcasts and gets an ANR dialog for every screen change even when the
     * handler is empty. Presence is sampled when a heartbeat payload is built
     * (Devices.heartbeatParams) and on the 60 s watchdog tick below.
     */
    private final Runnable presenceHeartbeat = () -> {
        if (!running) return;
        try {
            String server = Config.server(this);
            if (server.isEmpty()) return;
            // A standalone GET /v1/devices with the same heartbeat params the poll
            // carries: touches the registry entry (lastSeen) and stores presence.
            Http.getTextOrNull(server + "/v1/devices?"
                    + Devices.heartbeatParams(this), Config.token(this), 8000);
        } catch (Exception e) {
            Log.w(TAG, "presence heartbeat: " + e.getClass().getSimpleName());
        }
    };

    /**
     * Sample owner presence on the existing background handler (the watchdog
     * tick), so there is no receiver that a frozen process can be ANR'd for.
     * One immediate heartbeat only when the sampled state has not already gone
     * out with a regular poll payload — a busy→idle flip reaches the Mac
     * within one 60 s watchdog interval instead of waiting for the 240 s
     * long-poll to return.
     */
    private void samplePresence() {
        if (!running) return;
        String[] ps = Devices.presenceNow(this);
        if (!Devices.presenceUnsent(ps)) return;
        Log.i(TAG, "presence: " + ps[0]);
        presenceHeartbeat.run();
    }

    private final Runnable photoTask = () -> uploadNewest(false);

    @Override public void onCreate() {
        super.onCreate();
        createChannel();
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("OneZion Clip")
                .setContentText("Watching camera + clipboard")
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, n);
        }

        clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        thread = new HandlerThread("phoneclip");
        thread.start();
        bg = new Handler(thread.getLooper());
        // A killed process can leave cacheDir/transcribe chunks behind; drop
        // anything older than a day without blocking service creation.
        final Context appCtx = getApplicationContext();
        bg.post(() -> TranscribeJob.pruneOrphans(appCtx));

        // Owner presence is sampled by the poll payload and by pollWatchdog
        // below. No broadcast receiver: on ColorOS a frozen process still
        // receives SCREEN_ON/OFF and ANRs once per screen change.

        if (Config.lastPhotoTime(this) == 0) {
            Config.setLastPhotoTime(this, System.currentTimeMillis() / 1000L);
        }

        photoObserver = new ContentObserver(bg) {
            @Override public void onChange(boolean selfChange, Uri uri) {
                long now = SystemClock.uptimeMillis();
                if (now - lastPhotoEvent < 500) return;
                lastPhotoEvent = now;
                bg.removeCallbacks(photoTask);
                bg.postDelayed(photoTask, 1200);
            }
        };
        getContentResolver().registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, photoObserver);

        // No clipboard listener: Android 13+ denies background clipboard reads on
        // this ROM. Phone → Mac text/image goes through the Quick Settings tile.

        pollThread = new Thread(this::pollLoop, "mac-poll");
        pollThread.start();

        lastPollProgressMs = SystemClock.elapsedRealtime();
        bg.postDelayed(pollWatchdog, WATCHDOG_INTERVAL_MS);

        bg.postDelayed(this::checkUpdate, 45000);
        bg.postDelayed(dailyTask, 90000);

        if (Config.inferOn(this) || Config.mcpOn(this)) {
            bg.post(this::startInference);
        }
    }

    private final Runnable dailyTask = this::checkDaily;

    private void checkDaily() {
        bg.removeCallbacks(dailyTask);
        try {
            int hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
            long today = Jobs.startOfToday();
            if (Config.vlmOn(this) && hour >= Config.vlmHour(this)
                    && Config.lastVlmRun(this) < today) {
                Jobs.photoVlm(this, false);
            }
            if (Config.recOn(this) && hour >= Config.recHour(this)
                    && Config.lastRecRun(this) < today) {
                Jobs.recorderSync(this, false);
            }
        } catch (Exception e) {
            Log.w(TAG, "daily: " + e);
        }
        if (running) bg.postDelayed(dailyTask, 10L * 60 * 1000);
    }

    private void checkUpdate() {
        bg.removeCallbacks(updateTask);
        // Daily cadence lines up with the 24 h scratch cutoff. Runs off the main
        // thread and never touches files from an in-flight job.
        pruneDerived(this);
        Update.checkAndNotify(this);
        if (running) bg.postDelayed(updateTask, 24L * 60 * 60 * 1000);
    }

    /** derived/ holds compressed media and extracted audio; nothing outlives its job. */
    private static void pruneDerived(android.content.Context ctx) {
        File[] files = new File(ctx.getFilesDir(), "derived").listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
        for (File f : files) {
            if (f.isFile() && f.lastModified() < cutoff) f.delete();
        }
    }

    private final Runnable updateTask = this::checkUpdate;

    /** Mac-triggered self-update: download the staged APK and install it. */
    private void downloadAndInstallUpdate() {
        try {
            Update.Info info = Update.latest(this);
            if (info == null) {
                note("没有可用更新");
                return;
            }
            String installed = Update.installed(this);
            if (!Update.isNewer(info.version, installed)) {
                note("已是最新版本（" + installed + "）");
                return;
            }
            note("更新下载中 " + info.version);
            File apk = Update.download(this, info);
            UpdateActivity.install(this, apk, this::note);
        } catch (Exception e) {
            Log.w(TAG, "remote update: " + e);
            note("远程更新失败: " + e.getClass().getSimpleName());
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null && !Config.enabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String action = intent == null ? null : intent.getStringExtra("action");
        Log.i(TAG, "action: " + action);
        if ("newest".equals(action)) bg.post(() -> uploadNewest(true));
        if ("test".equals(action)) bg.post(this::sendTest);
        if ("push".equals(action)) bg.post(this::pushLocalClipQuietly);
        if ("update".equals(action)) bg.post(updateTask);
        if ("sharetest".equals(action)) bg.post(this::shareTest);
        if ("resetconfig".equals(action)) bg.post(() -> {
            String server = Config.server(this), token = Config.token(this);
            getSharedPreferences("phoneclip", MODE_PRIVATE).edit().clear().apply();
            Config.save(this, server, token);
            Config.setEnabled(this, true);
            Log.i(TAG, "config reset (server/token kept)");
        });
        if ("clearsettings".equals(action)) bg.post(() -> {
            Config.saveTranscribe(this, "", "", "", false);
            Config.saveVlm(this, false, "", "", "", Config.vlmHour(this));
            Log.i(TAG, "transcription and vision settings cleared");
        });
        if ("vlmtest".equals(action)) bg.post(() -> Jobs.photoVlm(this, true));
        if ("dumptrans".equals(action)) bg.post(() -> {
            String dump = "tBase=" + Config.tBase(this) + "\ntKey=" + Config.tKey(this)
                    + "\ntModel=" + Config.tModel(this)
                    + "\nvlmBase=" + Config.vlmBase(this)
                    + "\nvlmOn=" + Config.vlmOn(this)
                    + "\nvlmModel=" + Config.vlmModel(this)
                    + "\nlastVlm=" + Config.lastVlmRun(this);
            try {
                Transcription.syncToMac(this, "pc-settings-backup.txt", dump);
            } catch (Exception e) {
                Log.w(TAG, "dumptrans: " + e);
            }
        });
        if ("rectest".equals(action)) bg.post(() -> Jobs.recorderSync(this, true));
        if ("transcribetest".equals(action)) {
            String path = intent.getStringExtra("path");
            if (path != null) bg.post(() -> transcribeFile(new File(path)));
        }
        if ("compressaudiotest".equals(action)) {
            String path = intent.getStringExtra("path");
            if (path != null) bg.post(() -> {
                File f = new File(path);
                String base = f.getName();
                int dot = base.lastIndexOf('.');
                if (dot > 0) base = base.substring(0, dot);
                compressAudioAndSend(Uri.fromFile(f), base);
            });
        }
        if ("compresstest".equals(action)) {
            String path = intent.getStringExtra("path");
            if (path != null) bg.post(() -> compressFile(new File(path)));
        }
        if ("compressaudio".equals(action)) {
            String uri = intent.getStringExtra("uri");
            String name = intent.getStringExtra("name");
            if (uri != null) bg.post(() -> compressAudioAndSend(Uri.parse(uri), name));
        }
        if ("compress".equals(action)) {
            String uri = intent.getStringExtra("uri");
            String name = intent.getStringExtra("name");
            if (uri != null) bg.post(() -> compressAndSend(Uri.parse(uri), name));
        }
        if ("offer".equals(action)) {
            ArrayList<String> paths = intent.getStringArrayListExtra("paths");
            ArrayList<String> mimes = intent.getStringArrayListExtra("mimes");
            if (paths != null && !paths.isEmpty()) {
                bg.post(() -> offer(paths, mimes));
            }
        }
        if ("copy".equals(action)) {
            String text = intent.getStringExtra("text");
            if (text != null) bg.post(() -> {
                try {
                    clipboard.setPrimaryClip(ClipData.newPlainText("test", text));
                    Log.i(TAG, "copy action applied (" + text.length() + " ch)");
                } catch (Exception e) {
                    Log.w(TAG, "copy", e);
                }
            });
        }
        if ("inferon".equals(action)) bg.post(() -> {
            Config.setInferOn(this, true);
            Config.inferToken(this);
            startInference();
        });
        if ("inferoff".equals(action)) bg.post(() -> {
            Config.setInferOn(this, false);
            // The API can stay up for MCP even with the inference engine off.
            if (Config.mcpOn(this)) updateNotification();
            else stopInference();
        });
        if ("mcpon".equals(action)) bg.post(() -> {
            Config.setMcpOn(this, true);
            Config.apiToken(this);
            startInference();
        });
        if ("mcpoff".equals(action)) bg.post(() -> {
            Config.setMcpOn(this, false);
            if (Config.inferOn(this)) updateNotification();
            else stopInference();
        });
        if ("inferregen".equals(action)) bg.post(() -> {
            Config.regenerateInferToken(this);
            if (localApi != null) {
                stopInference();
                startInference();
            }
        });
        if ("inferdownload".equals(action)) bg.post(this::downloadModel);
        if ("update".equals(action)) bg.post(this::checkUpdate);
        if ("updatedownload".equals(action)) bg.post(this::downloadAndInstallUpdate);
        if ("inferimport".equals(action)) {
            String path = intent.getStringExtra("path");
            if (path != null) bg.post(() -> importModel(new File(path)));
        }
        if ("inferdelete".equals(action)) bg.post(() -> {
            new ModelStore(getExternalFilesDir("models"), ModelCatalog.S1).delete();
            Inference.get(this).unload();
            note("模型已删除");
        });
        if ("infertest".equals(action)) bg.post(this::inferSelfTest);
        if ("inferaudiotest".equals(action)) {
            String path = intent.getStringExtra("path");
            if (path != null) bg.post(() -> inferAudioTest(new File(path)));
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        stopInference();
        running = false;
        bg.removeCallbacks(pollWatchdog);
        abortPollConn();
        if (pollThread != null) pollThread.interrupt();
        if (photoObserver != null) {
            try { getContentResolver().unregisterContentObserver(photoObserver); } catch (Exception ignored) {}
        }
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    static void start(Context ctx) {
        Intent i = new Intent(ctx, ClipService.class);
        ctx.startForegroundService(i);
    }

    static void stop(Context ctx) {
        ctx.stopService(new Intent(ctx, ClipService.class));
    }

    // ---- photos ------------------------------------------------------------

    private void uploadNewest(boolean force) {
        String server = Config.server(this);
        if (server.isEmpty()) return;
        long since = force ? 0 : Config.lastPhotoTime(this);
        long lastId = force ? 0 : Config.lastPhotoId(this);
        boolean all = force || "all".equals(Config.scope(this));
        Media.Photo p = Media.newestPhoto(this, since, lastId, all);
        if (p == null) return;
        try {
            byte[] jpeg = Media.jpegFromUri(this, p.uri, 2560, 90);
            String name = URLEncoder.encode(jpegName(p.name), StandardCharsets.UTF_8.name());
            Http.post(server + "/v1/photo?name=" + name,
                    Config.token(this), "image/jpeg", jpeg);
            Config.setLastPhotoTime(this, p.dateAdded);
            Config.setLastPhotoId(this, p.id);
            photoRetries = 0;
            note("Photo → Mac (" + jpeg.length / 1024 + " KB)");
        } catch (Exception e) {
            Log.w(TAG, "photo upload failed", e);
            note("Photo failed: " + e.getClass().getSimpleName());
            if (photoRetries < 4) {
                photoRetries++;
                bg.postDelayed(photoTask, 5000L * photoRetries);
            }
        }
    }

    // ---- phone -> Mac clipboard -------------------------------------------

    private void pushLocalClipQuietly() {
        try {
            pushLocalClip();
            Log.i(TAG, "push: done");
        } catch (Exception e) {
            lastClipStamp = 0;
            Log.w(TAG, "push: " + e);
        }
    }

    private void pushLocalClip() throws Exception {
        String server = Config.server(this);
        if (server.isEmpty()) return;
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return;

        long stamp = clip.getDescription() == null ? 0 : clip.getDescription().getTimestamp();
        if (stamp != 0 && stamp == lastClipStamp) return;
        lastClipStamp = stamp;

        if (clip.getItemCount() > 1) {
            ArrayList<Uri> uris = new ArrayList<>();
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
            if (!uris.isEmpty()) {
                String hash = fileSig(uris);
                if (hash.equals(lastSentHash)) return;
                String batch = "c" + System.currentTimeMillis();
                for (int i = 0; i < uris.size(); i++) {
                    uploadUri(this, uris.get(i), displayName(this, uris.get(i)),
                            batch, i, uris.size());
                }
                lastSentHash = hash;
                note("Files → Mac (" + uris.size() + ")");
            }
            return;
        }

        ClipData.Item item = clip.getItemAt(0);

        Uri uri = item.getUri();
        CharSequence text = item.getText();

        if (uri != null && isImageUri(this, uri)) {
            // Our own ClipProvider URI means the Mac put this image here; sending
            // it back would echo. The authority check is a string compare — the
            // old hash required decoding and re-encoding the image.
            if (ClipProvider.AUTHORITY.equals(uri.getAuthority())) return;
            byte[] jpeg = Media.jpegFromUri(this, uri, 1600, 80);
            String hash = "i" + Media.sha1(jpeg);
            if (hash.equals(lastSentHash)) return;
            Http.post(server + "/v1/clip?kind=image", Config.token(this), "image/jpeg", jpeg);
            lastSentHash = hash;
            note("Image → Mac (" + jpeg.length / 1024 + " KB)");
        } else if (text != null) {
            String s = text.toString();
            if (s.isEmpty() || s.length() > 200000) return;
            byte[] body = s.getBytes(StandardCharsets.UTF_8);
            String hash = "t" + Media.sha1(body);
            if (hash.equals(lastSentHash)) return;
            Http.post(server + "/v1/clip?kind=text", Config.token(this),
                    "text/plain; charset=utf-8", body);
            lastSentHash = hash;
            note("Text → Mac (" + s.length() + " ch)");
        } else if (uri != null) {
            String hash = "f" + uri.getLastPathSegment();
            if (hash.equals(lastSentHash)) return;
            String name = displayName(this, uri);
            uploadUri(this, uri, name, null, 0, 1);
            lastSentHash = hash;
            note("File → Mac (" + name + ")");
        }
    }

    private static String fileSig(java.util.List<Uri> uris) {
        StringBuilder sb = new StringBuilder("f");
        for (Uri u : uris) sb.append(u.getLastPathSegment());
        return sb.toString();
    }

    // ---- Mac -> phone clipboard -------------------------------------------

    private void pollLoop() {
        int backoff = 3000;
        while (running) {
            String server = Config.server(this);
            if (server.isEmpty()) {
                sleep(15000);
                continue;
            }
            if (!server.equals(Config.lastServer(this))) {
                Config.setLastServer(this, server);
                lastRev = -1;
            }
            lastPollProgressMs = SystemClock.elapsedRealtime();
            try {
                String body = pollWithDeadline(server);
                backoff = 3000;
                lastPollProgressMs = SystemClock.elapsedRealtime();
                if (pollWasFailing) {
                    pollWasFailing = false;
                    Log.i(TAG, "poll: recovered");
                }
                if (body != null) applyRemote(body);
            } catch (Exception e) {
                if (!running) return;
                logPollFailure("pull: " + e);
                lastPollProgressMs = SystemClock.elapsedRealtime();
                sleep(backoff);
                backoff = Math.min(backoff * 2, 10000);
            }
        }
    }

    /**
     * One long-poll GET on a worker thread, with a hard deadline of waitMs + 30 s.
     * The mac-poll thread waits at most that long; on timeout it disconnect()s the
     * connection from outside, which unblocks even a socket wedged in CLOSE_WAIT —
     * the measured failure mode of 2026-12-02 that readTimeout alone cannot fix.
     */
    private String pollWithDeadline(String server) throws Exception {
        String url = server + "/v1/clip?rev=" + lastRev + "&wait=240"
                + "&" + Devices.heartbeatParams(this);
        final String token = Config.token(this);
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<String> result =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<Exception> error =
                new java.util.concurrent.atomic.AtomicReference<>();
        final int waitMs = 240_000;
        final long deadline = SystemClock.elapsedRealtime() + waitMs + POLL_DEADLINE_SLACK_MS;
        Thread worker = new Thread(() -> {
            try {
                result.set(Http.pollText(url, token, 265000, pollConnRef));
            } catch (Exception e) {
                error.set(e);
            } finally {
                done.countDown();
            }
        }, "mac-poll-get");
        worker.setDaemon(true);
        worker.start();
        if (!done.await(deadline - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "poll: watchdog abort after "
                    + (waitMs + POLL_DEADLINE_SLACK_MS) + "ms");
            abortPollConn();
            done.await(10, TimeUnit.SECONDS); // let the worker observe the abort
            if (!running) throw new InterruptedException("service stopped");
            throw new java.io.IOException("poll deadline exceeded");
        }
        Exception e = error.get();
        if (e != null) throw e;
        return result.get();
    }

    /** disconnect() the in-flight poll connection from a watchdog thread; safe if idle. */
    private void abortPollConn() {
        HttpURLConnection c = pollConnRef.conn;
        if (c != null) {
            try { c.disconnect(); } catch (Exception ignored) {}
        }
    }

    /**
     * In-service stall watchdog: if no poll attempt has started or completed for
     * over 6 minutes — something inside the loop is wedged (lock, file, socket) —
     * abort the live connection and log the stall once per event. The same
     * 60 s tick samples owner presence (the long-poll can be in flight for
     * 240 s, so a change must not wait for the next payload).
     */
    private final Runnable pollWatchdog = new Runnable() {
        @Override public void run() {
            if (!running) return;
            long idle = SystemClock.elapsedRealtime() - lastPollProgressMs;
            if (idle > POLL_STALL_LIMIT_MS) {
                Log.w(TAG, "poll: stalled >6m, restarting connection (idle "
                        + (idle / 1000) + "s)");
                abortPollConn();
                lastPollProgressMs = SystemClock.elapsedRealtime();
            }
            samplePresence();
            bg.postDelayed(this, WATCHDOG_INTERVAL_MS);
        }
    };

    /** Log the first transition into failure; suppresses the every-3 s retry spam. */
    private void logPollFailure(String detail) {
        if (pollWasFailing) return;
        pollWasFailing = true;
        Log.w(TAG, "poll: entering failure state — " + detail);
    }

    private void applyRemote(String body) throws Exception {
        JSONObject o = new JSONObject(body);
        long rev = o.getLong("rev");
        boolean reset = o.optBoolean("reset", false);
        String kind = o.optString("kind", "");
        if ("text".equals(kind)) {
            String text = o.optString("text", "");
            if (!text.isEmpty()) setTextClip(text);
        } else if ("image".equals(kind)) {
            String server = Config.server(this);
            byte[] png = Http.getBytes(server + o.getString("url"), Config.token(this));
            setImageClip(png);
        } else if ("file".equals(kind)) {
            applyRemoteFiles(o);
        }
        lastRev = reset ? -1 : rev;
        Config.setLastRev(this, lastRev);

        JSONObject cmd = o.optJSONObject("cmd");
        if (cmd != null) {
            // never block the long-poll while a file uploads
            new Thread(() -> handleCommand(cmd), "sidecar-cmd").start();
        }
    }

    // ---- sidecar: phone files for the Mac app -------------------------------

    private void handleCommand(JSONObject cmd) {
        String id = cmd.optString("id", "");
        String op = cmd.optString("op", "");
        String path = cmd.optString("path", "");
        try {
            if ("list".equals(op)) {
                postResult(id, listDir(path));
            } else if ("get".equals(op)) {
                File f = new File(path);
                if (!f.isFile() || !allowedPath(f)) throw new Exception("not a file");
                uploadSilent(this, f);
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("name", f.getName());
                res.put("size", f.length());
                postResult(id, res);
            } else if ("album".equals(op)) {
                int n = albumUpload(path, cmd.optInt("max", 200));
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("count", n);
                postResult(id, res);
            } else if ("thumb".equals(op)) {
                File f = new File(path);
                if (!f.isFile() || !allowedPath(f)) throw new Exception("not a file");
                byte[] jpeg = Media.jpegFromFile(f, 512, 70);
                String name = Media.sha1(jpeg) + ".jpg";
                String url = Config.server(this) + "/v1/file?name=" + name
                        + "&silent=1&dir=album&src="
                        + URLEncoder.encode(f.getAbsolutePath(), "UTF-8");
                Http.post(url, Config.token(this), "image/jpeg", jpeg);
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("name", f.getName());
                res.put("thumb", name);
                postResult(id, res);
            } else if ("push".equals(op)) {
                JSONArray files = cmd.optJSONArray("files");
                if (files == null || files.length() == 0) throw new Exception("missing files");
                String server = Config.server(this);
                if (server.isEmpty()) throw new Exception("未配置服务器");
                String dest = Config.fileDest(this);
                int saved = "clipboard".equals(dest)
                        ? applyClipboardFiles(files, System.currentTimeMillis(), server)
                        : receiveToFolder(files, server, dest);
                JSONObject res = new JSONObject();
                res.put("ok", saved > 0);
                res.put("count", saved);
                res.put("dest", dest);
                postResult(id, res);
            } else if ("update".equals(op)) {
                updateFromMac(id);
            } else if ("exec".equals(op)) {
                execCommand(id, cmd);
            } else {
                JSONObject res = new JSONObject();
                res.put("ok", false);
                res.put("error", "unknown op");
                postResult(id, res);
            }
        } catch (Exception e) {
            try {
                JSONObject res = new JSONObject();
                res.put("ok", false);
                res.put("error", e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage());
                postResult(id, res);
            } catch (Exception ignored) {}
        }
    }

    /**
     * op=update: fetch the Mac-staged APK and submit the install session.
     * The system still asks for a tap unless the app may install packages,
     * but the whole download path runs without touching the phone UI.
     */
    private void updateFromMac(String id) throws Exception {
        Update.Info info = Update.latest(this);
        String installed = Update.installed(this);
        JSONObject res = new JSONObject();
        res.put("installed", installed);
        if (info == null) {
            res.put("ok", false);
            res.put("error", "没有可用更新");
            postResult(id, res);
            return;
        }
        res.put("version", info.version);
        if (!Update.isNewer(info.version, installed)) {
            res.put("ok", true);
            res.put("upToDate", true);
            postResult(id, res);
            return;
        }
        File apk = Update.download(this, info);
        UpdateActivity.install(this, apk, msg -> {
            try {
                JSONObject done = new JSONObject();
                done.put("ok", msg.contains("安装已提交"));
                done.put("version", info.version);
                done.put("message", msg);
                postResult(id, done);
            } catch (Exception ignored) {}
        });
    }

    // ---- controlled exec (Shizuku) -----------------------------------------

    private static long execWindowStart;
    private static int execCount;

    private static synchronized boolean allowExec() {
        long now = SystemClock.elapsedRealtime();
        if (now - execWindowStart > 60_000) {
            execWindowStart = now;
            execCount = 0;
        }
        return ++execCount <= 30;
    }

    /**
     * op=exec: run one allowlisted argv with the shell user's identity.
     * The argv arrives as a JSON array; no shell string is ever built.
     */
    private void execCommand(String id, JSONObject cmd) throws Exception {
        if (!Config.remoteExec(this)) throw new Exception("remote exec disabled");
        if (!allowExec()) throw new Exception("rate limited");
        JSONArray arr = cmd.optJSONArray("argv");
        if (arr == null || arr.length() == 0) throw new Exception("missing argv");
        String[] argv = new String[arr.length()];
        for (int i = 0; i < arr.length(); i++) argv[i] = arr.optString(i, "");
        String refused = ExecPolicy.check(argv);
        if (refused != null) {
            Log.w(TAG, "exec refused: " + refused + " " + arr);
            throw new Exception("refused: " + refused);
        }
        Log.i(TAG, "exec " + arr);
        String raw = ShizukuBridge.exec(this, argv, cmd.optInt("timeoutMs", 15000));
        JSONObject res = new JSONObject(raw);
        res.put("ok", res.optInt("code", -1) == 0);
        res.put("argv", arr);
        postResult(id, res);
    }

    /** Walk one folder, upload small thumbnails; the Mac indexes each one as it lands. */
    private int albumUpload(String path, int max) throws Exception {
        File dir = new File(path.isEmpty() ? "/sdcard/DCIM/Camera" : path);
        if (!dir.isDirectory() || !allowedPath(dir)) throw new Exception("denied");
        requireAllFilesAccess(dir);
        File[] files = dir.listFiles();
        if (files == null) return 0;
        java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        int sent = 0;
        for (File f : files) {
            if (sent >= max) break;
            if (!f.isFile() || f.length() == 0) continue;
            if (!isImageUri(this, Uri.fromFile(f))) continue;
            try {
                byte[] jpeg = Media.jpegFromFile(f, 512, 70);
                String name = Media.sha1(jpeg) + ".jpg";
                String url = Config.server(this) + "/v1/file?name=" + name
                        + "&silent=1&dir=album&src="
                        + URLEncoder.encode(f.getAbsolutePath(), "UTF-8");
                Http.post(url, Config.token(this), "image/jpeg", jpeg);
                sent++;
            } catch (Exception e) {
                Log.w(TAG, "album thumb: " + f.getName(), e);
            }
        }
        return sent;
    }

    private JSONObject listDir(String path) throws Exception {
        File dir = new File(path.isEmpty() ? "/sdcard" : path);
        if (!dir.isDirectory() || !allowedPath(dir)) throw new Exception("denied");
        requireAllFilesAccess(dir);
        File[] files = dir.listFiles();
        JSONArray entries = new JSONArray();
        if (files != null) {
            java.util.Arrays.sort(files, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            });
            for (File f : files) {
                String name = f.getName();
                if (name.startsWith(".")) continue;
                if (dir.getName().equals("Android")
                        && (name.equals("data") || name.equals("obb"))) continue;
                JSONObject e = new JSONObject();
                e.put("name", name);
                e.put("dir", f.isDirectory());
                e.put("size", f.length());
                e.put("mtime", f.lastModified() / 1000L);
                entries.put(e);
                if (entries.length() >= 2000) break;
            }
        }
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("path", dir.getAbsolutePath());
        res.put("entries", entries);
        return res;
    }

    private boolean allowedPath(File f) throws Exception {
        String p = f.getCanonicalPath();
        return p.equals("/storage/emulated/0") || p.startsWith("/storage/emulated/0/");
    }

    /**
     * Without the special-access grant, File.listFiles on /storage/emulated/0 returns
     * a silently filtered (scoped-storage) view, so the sidecar would list a handful
     * of stale entries and downloads would fail with generic errors. Fail loudly
     * instead; the message travels to the Mac verbatim and the selftest matches on it.
     */
    private void requireAllFilesAccess(File dir) throws Exception {
        if (Build.VERSION.SDK_INT >= 30 && allowedPath(dir)
                && !Environment.isExternalStorageManager()) {
            throw new Exception("需要「所有文件访问」权限（设置 → 应用 → 特殊权限 → 所有文件访问）");
        }
    }

    private static String mimeOfPath(File f) {
        String n = f.getName().toLowerCase();
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".m4a")) return "audio/mp4";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    private void postResult(String id, JSONObject res) throws Exception {
        String url = Config.server(this) + "/v1/sidecar/result?id="
                + URLEncoder.encode(id, StandardCharsets.UTF_8.name());
        Http.post(url, Config.token(this), "application/json",
                res.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void sleep(int ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private void setTextClip(String text) {
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("Mac", text));
            lastSentHash = "t" + Media.sha1(text.getBytes(StandardCharsets.UTF_8));
            Log.i(TAG, "applied text clip (" + text.length() + " ch)");
        } catch (Exception e) {
            Log.w(TAG, "set text clip", e);
        }
    }

    private void setImageClip(byte[] png) throws Exception {
        File dir = new File(getFilesDir(), "clip");
        if (!dir.exists() && !dir.mkdirs()) return;
        File file = new File(dir, "mac.png");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(png);
        }
        Uri uri = Uri.parse("content://" + ClipProvider.AUTHORITY + "/clip/mac.png");
        clipboard.setPrimaryClip(ClipData.newUri(getContentResolver(), "Mac image", uri));
        // pushLocalClip skips ClipProvider URIs (they are Mac-originated), so no
        // echo hash is needed. It used to decode and re-encode the whole image
        // just to build one.
        Log.i(TAG, "applied image clip (" + png.length / 1024 + " KB)");
    }

    /**
     * Files from the Mac. Destination follows Config.fileDest: clipboard (default),
     * Download/ZionConnect or Documents/ZionConnect. Downloads stream to disk, so a
     * large batch never has to fit in memory.
     */
    private void applyRemoteFiles(JSONObject o) throws Exception {
        JSONArray arr = o.optJSONArray("files");
        if (arr == null || arr.length() == 0) return;
        String server = Config.server(this);
        if (server.isEmpty()) return;
        String dest = Config.fileDest(this);
        if (!"clipboard".equals(dest)) {
            receiveToFolder(arr, server, dest);
            return;
        }
        applyClipboardFiles(arr, o.optLong("rev", 0), server);
    }

    /** Save incoming files into the chosen public folder; returns how many landed. */
    private int receiveToFolder(JSONArray arr, String server, String dest) {
        int saved = 0;
        int skipped = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject f = arr.optJSONObject(i);
            if (f == null) continue;
            String url = f.optString("url", "");
            if (url.isEmpty()) { skipped++; continue; }
            long size = f.optLong("size", -1);
            if (size > 200L * 1024 * 1024) { skipped++; continue; }
            String name = safeName(f.optString("name", "file-" + i));
            if (saveToFolder(server + url, name, dest) == null) skipped++;
            else saved++;
        }
        String folder = "download".equals(dest) ? "下载/ZionConnect" : "文档/ZionConnect";
        if (saved == 0) {
            note(skipped > 0 ? "文件保存失败（" + skipped + " 个）" : "没有可保存的文件");
        } else {
            note("已保存到 " + folder + "（" + saved + " 个"
                    + (skipped > 0 ? "，跳过 " + skipped + " 个" : "") + "）");
        }
        return saved;
    }

    /** Insert a MediaStore row, stream the URL into it, then publish it. */
    private Uri saveToFolder(String url, String name, String dest) {
        boolean documents = "documents".equals(dest);
        String rel = (documents ? Environment.DIRECTORY_DOCUMENTS : Environment.DIRECTORY_DOWNLOADS)
                + "/ZionConnect";
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mimeOfPath(new File(name)));
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, rel);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri coll = documents
                ? MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                : MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        Uri uri;
        try {
            uri = getContentResolver().insert(coll, v);
        } catch (Exception e) {
            Log.w(TAG, "insert " + rel + ": " + e);
            return null;
        }
        if (uri == null) return null;
        try (OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new java.io.IOException("no output stream");
            long got = Http.getToStream(url, Config.token(this), out);
            if (got <= 0) throw new java.io.IOException("empty body");
        } catch (Exception e) {
            Log.w(TAG, "save to " + rel + ": " + e);
            getContentResolver().delete(uri, null, null);
            return null;
        }
        v.clear();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        getContentResolver().update(uri, v, null, null);
        return uri;
    }

    /** The classic path: files land in filesDir/share and go on the clipboard. */
    private int applyClipboardFiles(JSONArray arr, long rev, String server) throws Exception {
        File dir = new File(getFilesDir(), "share");
        if (!dir.exists() && !dir.mkdirs()) return 0;

        long total = 0;
        int skipped = 0;
        ArrayList<Uri> uris = new ArrayList<>();
        ArrayList<String> mimes = new ArrayList<>();
        // Names referenced by the clip we are about to publish. cleanup must
        // never delete these, even when the batch is larger than the retention
        // cap (a 24-file batch used to lose its four oldest files immediately).
        ArrayList<String> currentNames = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject f = arr.optJSONObject(i);
            if (f == null) continue;
            String url = f.optString("url", "");
            if (url.isEmpty()) continue;
            long size = f.optLong("size", -1);
            if (size > 150L * 1024 * 1024 || total + Math.max(size, 0) > 200L * 1024 * 1024) {
                skipped++;
                continue;
            }
            String name = safeName(f.optString("name", "file-" + i));
            File dst = new File(dir, "mac-" + rev + "-" + i + "-" + name);
            long got;
            try {
                got = Http.getToFile(server + url, Config.token(this), dst);
            } catch (Exception e) {
                // one missing file must not wedge the whole clip
                dst.delete();
                skipped++;
                continue;
            }
            if (got <= 0 || total + got > 200L * 1024 * 1024) {
                dst.delete();
                skipped++;
                continue;
            }
            total += got;
            uris.add(ShareActivity.shareUri(dst.getName()));
            currentNames.add(dst.getName());
            mimes.add(mimeOfPath(dst));
        }
        if (uris.isEmpty()) {
            if (skipped > 0) note("文件过大，已跳过 " + skipped + " 个");
            return 0;
        }

        ClipData clip;
        if (uris.size() == 1) {
            clip = ClipData.newUri(getContentResolver(), "Mac file", uris.get(0));
        } else {
            clip = new ClipData(new android.content.ClipDescription("Mac files",
                    mimes.toArray(new String[0])), new ClipData.Item(uris.get(0)));
            for (int i = 1; i < uris.size(); i++) {
                clip.addItem(new ClipData.Item(uris.get(i)));
            }
        }
        clipboard.setPrimaryClip(clip);
        StringBuilder sig = new StringBuilder("f");
        for (Uri u : uris) sig.append(u.getLastPathSegment());
        lastSentHash = sig.toString();
        try {
            ClipboardFiles.prune(dir, currentNames, ClipboardFiles.KEEP_OLDER);
        } catch (RuntimeException e) {
            // cleanup is best effort; the clip is already on the clipboard
            Log.w(TAG, "share prune", e);
        }
        note("文件已从 Mac 复制（" + uris.size() + " 个"
                + (skipped > 0 ? "，跳过 " + skipped + " 个" : "") + "）");
        Log.i(TAG, "applied file clip (" + uris.size() + " item(s), "
                + total / 1024 + " KB)");
        return uris.size();
    }

    private static String safeName(String raw) {
        String s = raw == null ? "" : raw.replace('/', '_').replace('\\', '_').trim();
        if (s.isEmpty() || ".".equals(s) || "..".equals(s)) s = "file";
        return s.length() > 120 ? s.substring(s.length() - 120) : s;
    }

    // ---- helpers -----------------------------------------------------------

    private void transcribeFile(File file) {
        try {
            String text = Transcription.run(this, file, "audio/mp4");
            Transcription.saveToDownloads(this, file.getName() + ".txt", text);
            if (Config.tSync(this)) {
                Transcription.syncToMac(this, file.getName() + ".txt", text);
            }
            note("转录完成：" + text.length() + " 字");
        } catch (Exception e) {
            Log.w(TAG, "transcribetest", e);
            note("转录失败：" + e.getClass().getSimpleName());
        }
    }

    private void compressFile(File file) {
        try {
            String base = file.getName();
            int dot = base.lastIndexOf('.');
            if (dot > 0) base = base.substring(0, dot);
            File out = VideoCompressor.compress(this, Uri.fromFile(file), base);
            ArrayList<Uri> uris = new ArrayList<>();
            uris.add(Uri.fromFile(out));
            ShareActivity.copyAndPublish(this, uris);
            note("压缩完成：" + out.length() / 1024 + " KB");
        } catch (Exception e) {
            Log.w(TAG, "compresstest", e);
            note("压缩失败：" + e.getClass().getSimpleName());
        }
    }

    private void shareTest() {
        try {
            Media.Photo p = Media.newestPhoto(this, 0, 0, true);
            if (p == null) {
                note("share test: no photo");
                return;
            }
            ArrayList<Uri> uris = new ArrayList<>();
            uris.add(p.uri);
            ShareActivity.copyAndPublish(this, uris);
            note("share test ok");
        } catch (Exception e) {
            Log.w(TAG, "share test", e);
            note("share test failed: " + e.getClass().getSimpleName());
        }
    }

    private void compressAudioAndSend(Uri uri, String name) {
        try {
            note("正在压缩音频…");
            File out = AudioCompressor.compress(this, uri, name == null ? "audio" : name);
            ArrayList<Uri> uris = new ArrayList<>();
            uris.add(Uri.fromFile(out));
            ShareActivity.copyAndPublish(this, uris);
            note("音频已压缩并发送（" + out.length() / 1024 + " KB）");
        } catch (Exception e) {
            Log.w(TAG, "compressaudio", e);
            note("音频压缩失败：" + e.getClass().getSimpleName());
        }
    }

    private void compressAndSend(Uri uri, String name) {
        try {
            note("正在压缩 720p…");
            File out = VideoCompressor.compress(this, uri, name == null ? "video" : name);
            ArrayList<Uri> uris = new ArrayList<>();
            uris.add(Uri.fromFile(out));
            ShareActivity.copyAndPublish(this, uris);
            note("已压缩并发送（" + out.length() / 1024 + " KB）");
        } catch (Exception e) {
            Log.w(TAG, "compress", e);
            note("压缩失败：" + e.getClass().getSimpleName());
        }
    }

    static boolean isRunning(Context ctx) {
        android.app.ActivityManager am =
                (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return false;
        for (android.app.ActivityManager.RunningServiceInfo info
                : am.getRunningServices(Integer.MAX_VALUE)) {
            if (ClipService.class.getName().equals(info.service.getClassName())) return true;
        }
        return false;
    }

    static int countDir(String path) throws Exception {
        File dir = new File(path);
        if (!dir.isDirectory()) throw new Exception("not a directory");
        String[] names = dir.list();
        if (names == null) throw new Exception("directory not readable");
        return names.length;
    }

    static boolean isImageUri(Context ctx, Uri uri) {
        String type = ctx.getContentResolver().getType(uri);
        if (type != null && type.startsWith("image/")) return true;
        String s = uri.toString().toLowerCase();
        return s.endsWith(".jpg") || s.endsWith(".jpeg") || s.endsWith(".png")
                || s.endsWith(".webp") || s.endsWith(".heic") || s.endsWith(".heif");
    }

    /** Send plain text to the Mac over the existing text-clip channel. */
    static void sendText(Context ctx, String text) throws Exception {
        String server = Config.server(ctx);
        if (server.isEmpty()) throw new java.io.IOException("未配置服务器");
        Http.post(server + "/v1/clip?kind=text", Config.token(ctx),
                "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    /** Runs only while an Activity is foreground, where clipboard reads are allowed. */
    static String sendClipboardNow(Context ctx) throws Exception {
        String server = Config.server(ctx);
        if (server.isEmpty()) return "未配置服务器";
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData clip = cm == null ? null : cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return "剪贴板为空";

        if (clip.getItemCount() > 1) {
            ArrayList<Uri> uris = new ArrayList<>();
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
            if (!uris.isEmpty()) {
                String batch = "c" + System.currentTimeMillis();
                for (int i = 0; i < uris.size(); i++) {
                    uploadUri(ctx, uris.get(i), displayName(ctx, uris.get(i)),
                            batch, i, uris.size());
                }
                return "已发送 " + uris.size() + " 个文件";
            }
        }

        ClipData.Item item = clip.getItemAt(0);
        Uri uri = item.getUri();
        if (uri != null && isImageUri(ctx, uri)) {
            byte[] jpeg = Media.jpegFromUri(ctx, uri, 1600, 80);
            Http.post(server + "/v1/clip?kind=image",
                    Config.token(ctx), "image/jpeg", jpeg);
            return "已发送图片 " + (jpeg.length / 1024) + " KB";
        }
        CharSequence text = item.getText();
        if (text == null || text.length() == 0) {
            if (uri != null) {
                String name = displayName(ctx, uri);
                uploadUri(ctx, uri, name, null, 0, 1);
                return "已发送文件 " + name;
            }
            return "剪贴板里没有文字";
        }
        byte[] body = text.toString().getBytes(StandardCharsets.UTF_8);
        Http.post(server + "/v1/clip?kind=text", Config.token(ctx),
                "text/plain; charset=utf-8", body);
        return "已发送文字 " + text.length() + " 字";
    }

    static String displayName(Context ctx, Uri uri) {
        String name = null;
        try (android.database.Cursor c = ctx.getContentResolver().query(uri,
                new String[] { android.provider.OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (Exception ignored) {}
        if (name == null || name.isEmpty()) {
            name = uri.getLastPathSegment();
        }
        if (name == null || name.isEmpty()) name = "file";
        return name.replace('/', '_');
    }

    static String mimeOf(Context ctx, Uri uri) {
        String t = ctx.getContentResolver().getType(uri);
        return t == null ? "application/octet-stream" : t;
    }

    static void uploadUri(Context ctx, Uri uri, String name, String batch,
                          int index, int total) throws Exception {
        String url = Config.server(ctx) + "/v1/file?name="
                + URLEncoder.encode(name, StandardCharsets.UTF_8.name());
        if (batch != null) {
            url += "&batch=" + URLEncoder.encode(batch, "UTF-8") + "&i=" + index + "&n=" + total;
        }
        long len = -1;
        try (android.content.res.AssetFileDescriptor afd =
                     ctx.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (afd != null) len = afd.getLength();
        } catch (Exception ignored) {}
        java.io.InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new java.io.IOException("no stream");
        Http.postStream(url, Config.token(ctx), mimeOf(ctx, uri), in, len);
    }

    /** Files already copied into our storage by ShareActivity. */
    private void offer(ArrayList<String> paths, ArrayList<String> mimes) {
        String server = Config.server(this);
        if (server.isEmpty()) return;
        try {
            if (paths.size() == 1 && mimes != null && !mimes.isEmpty()
                    && mimes.get(0).startsWith("image/")) {
                File f = new File(paths.get(0));
                byte[] jpeg = Media.jpegFromFile(f, 2560, 90);
                String name = URLEncoder.encode(jpegName(stripStamp(f.getName())),
                        StandardCharsets.UTF_8.name());
                Http.post(server + "/v1/photo?name=" + name,
                        Config.token(this), "image/jpeg", jpeg);
                note("Photo → Mac (" + jpeg.length / 1024 + " KB)");
                return;
            }
            String batch = "b" + System.currentTimeMillis();
            for (int i = 0; i < paths.size(); i++) {
                File f = new File(paths.get(i));
                String mime = mimes != null && i < mimes.size()
                        ? mimes.get(i) : "application/octet-stream";
                uploadPath(this, f, mime, batch, i, paths.size());
            }
            note(paths.size() == 1 ? "File → Mac" : "Files → Mac (" + paths.size() + ")");
        } catch (Exception e) {
            Log.w(TAG, "offer", e);
            note("Send failed: " + e.getClass().getSimpleName());
        }
    }

    static void uploadPath(Context ctx, File file, String mime, String batch,
                           int index, int total) throws Exception {
        String name = URLEncoder.encode(stripStamp(file.getName()),
                StandardCharsets.UTF_8.name());
        String url = Config.server(ctx) + "/v1/file?name=" + name
                + "&batch=" + URLEncoder.encode(batch, "UTF-8")
                + "&i=" + index + "&n=" + total;
        java.io.InputStream in = new java.io.FileInputStream(file);
        Http.postStream(url, Config.token(ctx), mime, in, file.length());
    }

    /** Sidecar download: save on the Mac without touching its clipboard. */
    static void uploadSilent(Context ctx, File file) throws Exception {
        String name = URLEncoder.encode(file.getName(), StandardCharsets.UTF_8.name());
        String url = Config.server(ctx) + "/v1/file?name=" + name + "&silent=1";
        java.io.InputStream in = new java.io.FileInputStream(file);
        Http.postStream(url, Config.token(ctx), mimeOfPath(file), in, file.length());
    }

    private static String stripStamp(String name) {
        int dash = name.indexOf('-');
        if (dash < 0) return name;
        int dash2 = name.indexOf('-', dash + 1);
        if (dash2 < 0) return name;
        String head = name.substring(0, dash);
        if (head.isEmpty() || !head.matches("\\d+")) return name;
        return name.substring(dash2 + 1);
    }

    private void sendTest() {
        String server = Config.server(this);
        if (server.isEmpty()) return;
        try {
            Http.post(server + "/v1/photo?name=test.jpg",
                    Config.token(this), "image/jpeg", testJpeg());
            note("Test image → Mac");
        } catch (Exception e) {
            note("Test failed: " + e.getClass().getSimpleName());
        }
    }

    static byte[] testJpeg() {
        Bitmap bmp = Bitmap.createBitmap(640, 400, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.rgb(20, 24, 38));
        c.drawRect(0, 0, 640, 400, p);
        p.setColor(Color.rgb(120, 220, 180));
        c.drawCircle(320, 200, 90, p);
        p.setColor(Color.WHITE);
        p.setTextSize(36);
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText("PhoneClip test", 320, 340, p);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out);
        bmp.recycle();
        return out.toByteArray();
    }

    private static String jpegName(String name) {
        if (name == null || name.isEmpty()) return "photo.jpg";
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        return base + ".jpg";
    }

    // ---- local inference ----------------------------------------------------

    private void startInference() {
        if (!Config.inferOn(this) && !Config.mcpOn(this)) {
            stopInference();
            return;
        }
        if (localApi != null && localApi.isRunning()) return;
        try {
            // The same HTTP server carries inference, MCP and the /v1/phone
            // mirror. The MCP switch alone must start it even with inference off.
            mcpHandler = new McpHandler(
                    new McpHandler.Gate() {
                        @Override public boolean enabled() {
                            return Config.mcpOn(ClipService.this);
                        }

                        @Override public String token() {
                            return Config.apiToken(ClipService.this);
                        }
                    },
                    new PhoneTools(this), versionName());
            localApi = new LocalApi(Inference.get(this), Config.inferToken(this),
                    ModelCatalog.S1_ID, mcpHandler);
            localApi.start();
            updateNotification();
            Log.i(TAG, "local api listening on " + LocalApi.PORT);
        } catch (Exception e) {
            Log.w(TAG, "local api start failed: " + e);
            localApi = null;
            if (mcpHandler != null) {
                mcpHandler.close();
                mcpHandler = null;
            }
            note("本地 API 启动失败");
        }
        // Idle-unload watchdog lives with the API. It used to be scheduled once
        // in onCreate, so enabling inference later never unloaded the model.
        bg.removeCallbacks(inferIdleTask);
        if (localApi != null && localApi.isRunning()) {
            bg.postDelayed(inferIdleTask, 60_000);
        }
    }

    private void stopInference() {
        bg.removeCallbacks(inferIdleTask);
        if (localApi != null) {
            localApi.stop();
            localApi = null;
        }
        if (mcpHandler != null) {
            mcpHandler.close();
            mcpHandler = null;
        }
        try { Inference.get(this).unload(); } catch (Throwable ignored) {}
        updateNotification();
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.4.31-mcp";
        }
    }

    /** Unloads the model after 10 idle minutes; backs off while nothing is loaded. */
    private final Runnable inferIdleTask = new Runnable() {
        @Override public void run() {
            if (!running || localApi == null || !localApi.isRunning()) return;
            Inference inf = Inference.get(ClipService.this);
            inf.checkIdle(System.currentTimeMillis());
            long delay = inf.status().state == InferenceStatus.State.READY ? 60_000L : 300_000L;
            bg.postDelayed(this, delay);
        }
    };

    private void downloadModel() {
        ModelStore store = new ModelStore(getExternalFilesDir("models"), ModelCatalog.S1);
        if (store.isInstalled()) {
            note("模型已就绪");
            return;
        }
        try {
            store.download(false, this::isMetered, (done, total) -> {
                note("模型下载 " + (total > 0 ? done * 100 / total : 0) + "%");
                return running;
            });
            note("模型下载完成");
        } catch (ModelStore.MeteredException e) {
            note("等待 Wi-Fi");
        } catch (ModelStore.PausedException e) {
            note("下载已暂停");
        } catch (Exception e) {
            Log.w(TAG, "model download: " + e);
            note("模型下载失败");
        }
    }

    private void importModel(File file) {
        ModelStore store = new ModelStore(getExternalFilesDir("models"), ModelCatalog.S1);
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            store.importFrom(in, (done, total) -> {
                note("模型导入 " + (total > 0 ? done * 100 / total : 0) + "%");
                return running;
            });
            note("模型导入完成");
        } catch (Exception e) {
            Log.w(TAG, "model import: " + e);
            note("模型导入失败");
        }
    }

    private boolean isMetered() {
        android.net.ConnectivityManager cm =
                (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        return cm != null && cm.isActiveNetworkMetered();
    }

    private void inferSelfTest() {
        try {
            byte[] jpeg = readFile(new File("/sdcard/Download/pc_test.jpg"));
            Inference.Result r = Inference.get(this).generate(
                    new Inference.Request.Builder()
                            .text("用中文描述这张图")
                            .imageJpeg(jpeg)
                            .maxTokens(128)
                            .build());
            Transcription.syncToMac(this, "pc-infer-test.txt",
                    "text=" + r.text + "\nbackend=" + r.backend
                            + "\nelapsedMs=" + r.elapsedMs);
            note("推理测试 OK · " + r.elapsedMs + "ms");
        } catch (Throwable t) {
            try {
                Transcription.syncToMac(this, "pc-infer-test.txt", "error=" + t);
            } catch (Exception ignored) {}
            note("推理测试失败");
        }
    }

    private void inferAudioTest(File file) {
        try {
            byte[] wav = readFile(file);
            Inference.Result r = Inference.get(this).generate(
                    new Inference.Request.Builder()
                            .text("把这段音频转写成中文")
                            .audioWav(wav)
                            .maxTokens(128)
                            .build());
            Transcription.syncToMac(this, "pc-infer-audio.txt",
                    "text=" + r.text + "\nbackend=" + r.backend
                            + "\nelapsedMs=" + r.elapsedMs);
        } catch (Throwable t) {
            try {
                Transcription.syncToMac(this, "pc-infer-audio.txt",
                        "audio_unsupported=" + t.getClass().getSimpleName());
            } catch (Exception ignored) {}
        }
    }

    private static byte[] readFile(File f) throws java.io.IOException {
        try (java.io.InputStream in = new java.io.FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private void updateNotification() {
        boolean api = localApi != null && localApi.isRunning();
        note(api ? "Watching camera + clipboard · 本地 API :" + LocalApi.PORT
                : "Watching camera + clipboard");
    }

    private void note(String text) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.notify(NOTIF_ID, new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setContentTitle("OneZion Clip")
                    .setContentText(text)
                    .setOngoing(true)
                    .build());
        } catch (Exception ignored) {}
    }

    private void createChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(
                CHANNEL, "Clip bridge", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }
}
