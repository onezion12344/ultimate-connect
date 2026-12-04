package ai.onezion.phoneclip;

import android.app.KeyguardManager;
import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Device identity, declared capabilities, live runtime, and the Mac's device list. */
final class Devices {
    static final String KIND_PHONE = "phone";

    static final class Device {
        String id = "";
        String kind = KIND_PHONE;
        String name = "";
        String addr = "";
        boolean online;
        boolean self;
        long lastSeen;
        final List<String> caps = new ArrayList<>();
        JSONObject runtime = new JSONObject();
    }

    private Devices() {}

    // ---- identity ----------------------------------------------------------

    static String selfId(Context c) {
        String id = null;
        try {
            id = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ANDROID_ID);
        } catch (Exception ignored) {}
        if (id == null || id.length() < 8 || "unknown".equals(id)) {
            id = String.format(java.util.Locale.ROOT, "%08x",
                    (Build.FINGERPRINT + "|" + Build.MODEL).hashCode());
        }
        return KIND_PHONE + "-" + id.substring(0, 8).toLowerCase(java.util.Locale.ROOT);
    }

    static String[] caps() {
        return new String[] { "clipboard", "photos", "files",
                "transcribe", "compress", "inference" };
    }

    static String capsCsv() {
        return join(java.util.Arrays.asList(caps()), ",");
    }

    static String modelSummary() {
        String model = Build.MODEL == null ? "Android" : Build.MODEL.trim();
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        if (!maker.isEmpty()
                && !model.toLowerCase(java.util.Locale.ROOT)
                        .startsWith(maker.toLowerCase(java.util.Locale.ROOT))) {
            model = maker + " " + model;
        }
        return model + " · Android " + Build.VERSION.RELEASE;
    }

    // ---- live state --------------------------------------------------------

    static JSONObject runtime(Context c) {
        JSONObject o = new JSONObject();
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0);
            o.put("version", pi.versionName == null ? "" : pi.versionName);
            o.put("versionCode", pi.versionCode);

            JSONObject inf = new JSONObject();
            boolean on = Config.inferOn(c);
            inf.put("on", on);
            inf.put("model", ModelCatalog.S1_ID);
            inf.put("downloaded", new ModelStore(
                    c.getExternalFilesDir("models"), ModelCatalog.S1).isInstalled());
            inf.put("loaded", Inference.get(c).status().loaded());
            o.put("inference", inf);

            JSONObject adb = new JSONObject();
            adb.put("enabled", Settings.Global.getInt(c.getContentResolver(),
                    Settings.Global.ADB_ENABLED, 0) == 1);
            o.put("adb", adb);

            JSONObject battery = new JSONObject();
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            battery.put("ignoring", pm != null
                    && pm.isIgnoringBatteryOptimizations(c.getPackageName()));
            o.put("battery", battery);
        } catch (Exception ignored) {}
        return o;
    }

    static String bestAddress() {
        return PhoneAddresses.best(nonLoopbackIpv4());
    }

    /**
     * The IPv4 addresses the API would actually serve: Tailscale 100.64/10
     * first, then RFC1918. Public, loopback and IPv6 addresses are dropped so the
     * MCP / API row never shows an endpoint a computer cannot reach.
     */
    static List<String> nonLoopbackIpv4() {
        List<String> all = new ArrayList<>();
        try {
            for (java.net.NetworkInterface ni
                    : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    java.net.InetAddress a = ia.getAddress();
                    if (!(a instanceof java.net.Inet4Address)) continue;
                    String h = a.getHostAddress();
                    if (h == null) continue;
                    if (!all.contains(h)) all.add(h);
                }
            }
        } catch (Exception ignored) {}
        return PhoneAddresses.filter(all);
    }

    /** Reachable address for other devices: inference port only when the API is on. */
    static String address(Context c) {
        String host = bestAddress();
        return Config.inferOn(c) ? host + ":8765" : host;
    }

    // ---- owner presence ----------------------------------------------------

    /**
     * Pure state rule (host-tested): screen on + unlocked = busy, else idle.
     * Kept as the delegator the native tree's tests/logic_test.sh calls
     * ({@code "busy".equals(Devices.presenceState(true, false))}); the rule
     * itself lives in {@link Presence#stateOf}.
     */
    static String presenceState(boolean interactive, boolean keyguardLocked) {
        return Presence.stateOf(interactive, keyguardLocked);
    }

    /**
     * Owner presence as the agent-consumed pair (state, since-epoch-seconds).
     * busy = screen interactive AND keyguard not locked; everything else (screen
     * off, lock screen showing) is idle — an agent may drive the phone then.
     * Both reads are cheap binder calls, safe inside the poll path.
     *
     * Presence is SAMPLED, never received. The SCREEN_ON / SCREEN_OFF /
     * USER_PRESENT receiver was removed after the Ace ANR evidence (29 ANRs in
     * one night; the process was frozen by ColorOS and every screen broadcast
     * still produced an ANR dialog). The pair is sampled when a heartbeat
     * payload is built and on ClipService's 60 s watchdog tick. The
     * state-change and since rules live in the pure, host-tested {@link Presence}.
     */
    private static final Presence presence = new Presence();

    static String[] presenceNow(Context c) {
        return presence.sample(isInteractive(c), isKeyguardLocked(c),
                System.currentTimeMillis() / 1000L);
    }

    /** Record the presence pair an outgoing heartbeat carries. */
    static void markPresenceSent(String[] ps) {
        presence.markSent(ps);
    }

    /** True when the sampled state has not gone out in a heartbeat yet. */
    static boolean presenceUnsent(String[] ps) {
        return presence.unsent(ps);
    }

    private static boolean isInteractive(Context c) {
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isKeyguardLocked(Context c) {
        try {
            KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Exception e) {
            return false;
        }
    }

    // ---- heartbeat / transport --------------------------------------------

    /**
     * The poll loop calls this every ~3-10 s. {@link #runtime(Context)} can block
     * (Inference.lock, file stat) and once wedged the whole long-poll stalls with it —
     * the measured CLOSE_WAIT stall of 2026-12-02. So the expensive runtime payload is
     * cached and refreshed on a helper thread with a hard timeout; heartbeatParams
     * itself only does cheap string work plus the presence sample (two short
     * power/keyguard reads) and returns promptly.
     */
    static String heartbeatParams(Context c) {
        // Sample once per payload: the pair appended below is exactly the pair
        // recorded as sent, so the 60 s sampler's unsent() check stays truthful.
        String[] ps = presenceNow(c);
        markPresenceSent(ps);
        StringBuilder sb = new StringBuilder();
        sb.append("dev=").append(enc(selfId(c)))
                .append("&devkind=").append(KIND_PHONE)
                .append("&devname=").append(enc(Config.deviceName(c)))
                .append("&caps=").append(enc(capsCsv()))
                .append("&addr=").append(enc(address(c)))
                .append("&runtime=").append(enc(runtimeCached(c).toString()))
                .append("&").append(presenceParams(ps));
        return sb.toString();
    }

    /** presence=busy|idle&presence_since=<epoch s> — the unchanged wire shape. */
    static String presenceParams(String[] ps) {
        return "presence=" + ps[0] + "&presence_since=" + ps[1];
    }

    /** Runtime payload older than this is refreshed on a helper thread. */
    static final long RUNTIME_TTL_MS = 60_000;
    /** Hard cap on one background runtime refresh; the cache keeps the old value past it. */
    static final long RUNTIME_REFRESH_TIMEOUT_MS = 2_000;

    private static volatile JSONObject runtimeCache;
    private static volatile long runtimeCacheAtMs; // elapsedRealtime stamp of the cache
    /** CAS guard: at most one refresh in flight at a time. */
    private static final AtomicBoolean runtimeRefreshing = new AtomicBoolean(false);

    /**
     * Prompt, never-blocking view of the runtime payload. First call ever may compute
     * synchronously once (service startup, still cheap on a healthy device); after that
     * the cache answers immediately and staleness only schedules background work —
     * the caller never waits for it.
     */
    private static JSONObject runtimeCached(Context c) {
        JSONObject cached = runtimeCache;
        if (cached == null) {
            JSONObject fresh = computeRuntimeGuarded(c);
            runtimeCache = fresh;
            runtimeCacheAtMs = SystemClock.elapsedRealtime();
            return fresh;
        }
        long age = SystemClock.elapsedRealtime() - runtimeCacheAtMs;
        if (runtimeNeedsRefresh(cached != null, age, runtimeRefreshing.get())
                && runtimeRefreshing.compareAndSet(false, true)) {
            startRuntimeRefresh(c.getApplicationContext());
        }
        return cached;
    }

    /**
     * Pure staleness rule (also covered by logic_test.sh): a cache needs a refresh
     * when it exists, is at least {@link #RUNTIME_TTL_MS} old, and no refresh is
     * already in flight. The first-ever call computes synchronously instead.
     */
    static boolean runtimeNeedsRefresh(boolean hasCache, long ageMs, boolean refreshInFlight) {
        return hasCache && ageMs >= RUNTIME_TTL_MS && !refreshInFlight;
    }

    /**
     * {@link #runtime(Context)} on a helper thread with a 2 s hard timeout, so a
     * wedged Inference.lock or file stat can only burn throwaway daemon threads,
     * never the poll loop. Two tiny threads per refresh, at most once per 60 s.
     */
    private static void startRuntimeRefresh(Context app) {
        Future<?> f;
        try {
            f = refreshPool().submit(() -> {
                JSONObject fresh = computeRuntimeGuarded(app);
                runtimeCache = fresh;
                runtimeCacheAtMs = SystemClock.elapsedRealtime();
            });
        } catch (RejectedExecutionException e) {
            // previous refresh still wedged in the single-thread pool; keep old cache
            runtimeRefreshing.set(false);
            return;
        }
        Thread watchdog = new Thread(() -> {
            try {
                f.get(RUNTIME_REFRESH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                // hung compute; interrupt it — a blocked lock wait may still ignore
                // the interrupt, in which case later refreshes just keep the old cache
                f.cancel(true);
            } catch (Exception ignored) {
            } finally {
                runtimeRefreshing.set(false);
            }
        }, "runtime-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    /** Single-thread pool for runtime refreshes; daemons so they never pin the process. */
    private static ExecutorService refreshPool() {
        synchronized (Devices.class) {
            if (refreshPoolInstance == null) {
                refreshPoolInstance = new ThreadPoolExecutor(
                        0, 1, 30L, TimeUnit.SECONDS,
                        new SynchronousQueue<>(),
                        r -> {
                            Thread t = new Thread(r, "runtime-refresh");
                            t.setDaemon(true);
                            return t;
                        });
            }
            return refreshPoolInstance;
        }
    }

    private static ExecutorService refreshPoolInstance;

    /** runtime() without the chance of an escape; never throws. */
    private static JSONObject computeRuntimeGuarded(Context c) {
        try {
            return runtime(c);
        } catch (Throwable t) {
            return new JSONObject(); // an empty runtime beats a wedged heartbeat
        }
    }

    private static volatile long serverNow;

    /** The Mac's clock from the last successful fetch; ages must not mix clocks. */
    static long now() {
        long s = serverNow;
        return s > 0 ? s : System.currentTimeMillis() / 1000;
    }

    static List<Device> fetch(Context c) throws Exception {
        String server = Config.server(c);
        if (server.isEmpty()) throw new java.io.IOException("未配置服务器");
        String body = Http.getTextOrNull(
                server + "/v1/devices?" + heartbeatParams(c), Config.token(c), 8000);
        List<Device> out = new ArrayList<>();
        if (body == null) return out;
        JSONObject o = new JSONObject(body);
        long now = o.optLong("now", 0);
        if (now > 0) serverNow = now;
        JSONArray arr = o.optJSONArray("devices");
        if (arr == null) return out;
        String self = selfId(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject d = arr.optJSONObject(i);
            if (d == null) continue;
            Device dev = new Device();
            dev.id = d.optString("id", "");
            dev.kind = d.optString("kind", KIND_PHONE);
            dev.name = d.optString("name", dev.id);
            dev.addr = d.optString("addr", "");
            dev.online = d.optBoolean("online", false);
            dev.lastSeen = d.optLong("last_seen", 0);
            dev.self = dev.id.equals(self);
            JSONArray caps = d.optJSONArray("caps");
            if (caps != null) {
                for (int j = 0; j < caps.length(); j++) {
                    String cap = caps.optString(j, "");
                    if (!cap.isEmpty()) dev.caps.add(cap);
                }
            }
            JSONObject rt = d.optJSONObject("runtime");
            if (rt != null) dev.runtime = rt;
            out.add(dev);
        }
        return out;
    }

    /** Rename a device in the Mac's registry. The Mac refuses to rename itself. */
    static boolean rename(Context c, String id, String name) throws Exception {
        String server = Config.server(c);
        if (server.isEmpty()) return false;
        String body = Http.post(
                server + "/v1/devices/update?id=" + enc(id) + "&name=" + enc(name),
                Config.token(c), "text/plain", new byte[0]);
        return new JSONObject(body).optBoolean("ok", false);
    }

    static boolean remove(Context c, String id) throws Exception {
        String server = Config.server(c);
        if (server.isEmpty()) return false;
        String body = Http.post(
                server + "/v1/devices/remove?id=" + enc(id),
                Config.token(c), "text/plain", new byte[0]);
        return new JSONObject(body).optBoolean("ok", false);
    }

    // ---- presentation helpers ---------------------------------------------

    static String capLabel(String cap) {
        switch (cap) {
            case "clipboard": return "剪贴板";
            case "photos": return "照片";
            case "files": return "文件";
            case "transcribe": return "转写";
            case "compress": return "压缩";
            case "inference": return "推理";
            case "index": return "索引";
            case "album": return "相册";
            case "adb": return "ADB";
            case "vpn": return "VPN";
            default: return ""; // unknown caps are ignored, not errors
        }
    }

    static String capsLine(List<String> caps) {
        List<String> labels = new ArrayList<>();
        for (String cap : caps) {
            String label = capLabel(cap);
            if (!label.isEmpty()) labels.add(label);
        }
        return join(labels, " · ");
    }

    static String runtimeSummary(JSONObject o) {
        if (o == null) return "";
        List<String> parts = new ArrayList<>();
        String ver = o.optString("version", "");
        if (!ver.isEmpty()) parts.add("v" + ver);
        addRuntimeState(o, parts);
        return join(parts, " · ");
    }

    /**
     * Runtime conditions only. The detail sheet shows the version in its own
     * 版本 row, so repeating it in 运行状态 would be noise.
     */
    static String runtimeState(JSONObject o) {
        if (o == null) return "";
        List<String> parts = new ArrayList<>();
        addRuntimeState(o, parts);
        return join(parts, " · ");
    }

    private static void addRuntimeState(JSONObject o, List<String> parts) {
        JSONObject inf = o.optJSONObject("inference");
        if (inf != null) {
            String model = inf.optString("model", "");
            String label = model.startsWith("gemma-4") ? "Gemma 4 E2B"
                    : (model.isEmpty() ? "推理" : model);
            String state;
            if (!inf.optBoolean("on", false)) state = "服务未开";
            else if (inf.optBoolean("loaded", false)) state = "已加载";
            else if (inf.optBoolean("downloaded", false)) state = "已下载 · 未加载";
            else state = "未下载";
            parts.add("推理：" + label + " " + state);
        }
        JSONObject adb = o.optJSONObject("adb");
        if (adb != null) parts.add(adb.optBoolean("enabled", false) ? "ADB 已开启" : "ADB 未开启");
        JSONObject battery = o.optJSONObject("battery");
        if (battery != null) {
            parts.add(battery.optBoolean("ignoring", false) ? "后台不受限" : "电池优化开启");
        }
    }

    /**
     * The 本机 card's attention line: only conditions that need the owner.
     * Empty means nothing to flag and the line is hidden. Pure, host-tested.
     */
    static String attentionLine(JSONObject runtime, boolean running) {
        StringBuilder sb = new StringBuilder();
        if (!running) sb.append("服务未启动");
        if (runtime != null) {
            JSONObject battery = runtime.optJSONObject("battery");
            if (battery != null && !battery.optBoolean("ignoring", true)) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("后台受限，可能断连");
            }
            JSONObject inference = runtime.optJSONObject("inference");
            if (inference != null && inference.optBoolean("on", false)
                    && !inference.optBoolean("downloaded", true)) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("推理模型未下载");
            }
        }
        return sb.toString();
    }

    /**
     * True for registry ids shaped like a real device. The Mac registry can
     * hold probe leftovers (probe-00000000); those are display noise only.
     */
    static boolean isDisplayableId(String id) {
        return id != null && id.matches("^(phone|mac)-[0-9a-f]{8}$");
    }

    static String ago(long epoch, long now) {
        if (epoch <= 0) return "未知";
        long s = Math.max(0, now - epoch);
        if (s < 60) return "刚刚";
        if (s < 3600) return (s / 60) + " 分钟前";
        if (s < 86400) return (s / 3600) + " 小时前";
        return (s / 86400) + " 天前";
    }

    static boolean accessibilityEnabled(Context c) {
        try {
            String list = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (list == null) return false;
            String needle = c.getPackageName() + "/";
            for (String item : list.split(":")) {
                if (item.startsWith(needle)) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return "";
        }
    }

    static String join(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isEmpty()) continue;
            if (sb.length() > 0) sb.append(sep);
            sb.append(p);
        }
        return sb.toString();
    }
}
