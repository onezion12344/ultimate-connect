package ai.onezion.phoneclip;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Screen-time timeline logic, pure Java so the host test suite can exercise it
 * without a device. The Android usage collector feeds it a {@link Usage} row;
 * the UI only reads the resulting {@link Day}.
 *
 * The metadata-only model has no screen-content input: foreground app intervals
 * come from UsageStatsManager, and idle gaps split cards instead of counting a
 * forgotten foreground app all day.
 */
final class ScreenTimeLogic {
    static final long MIN_SEGMENT_MS = 10_000L;
    static final long IDLE_GAP_MS = 5 * 60_000L;
    static final long MERGE_GAP_MS = 2 * 60_000L;
    static final int MAX_SUMMARY = 160;

    static final class Ev {
        final long ts;
        final String kind;
        final String pkg;
        final String title;
        final String text;

        Ev(long ts, String kind, String pkg, String title, String text) {
            this.ts = ts;
            this.kind = kind == null ? "" : kind;
            this.pkg = pkg == null ? "" : pkg;
            this.title = title == null ? "" : title;
            this.text = text == null ? "" : text;
        }
    }

    static final class Seg {
        long start;
        long end;
        String pkg = "";
        String app = "";
        String title = "";
        String category = "other";
        String summary = "";
        String source = "a11y";
        int frames;

        long ms() { return Math.max(0, end - start); }
    }

    static final class Usage {
        long screenOnMs;
        int unlocks;
        long firstUse;
        long lastUse;
        final long[] hourMs = new long[24];
        final LinkedHashMap<String, Long> appMs = new LinkedHashMap<>();
        final LinkedHashMap<String, Integer> appOpens = new LinkedHashMap<>();
        /** Foreground intervals for the day, used when accessibility produced no
         *  timeline (e.g. the service was enabled after the fact). */
        final List<long[]> fg = new ArrayList<>();
        final List<String> fgPkg = new ArrayList<>();

        long hourSum() {
            long n = 0;
            for (long v : hourMs) n += v;
            return n;
        }
    }

    static final class Day {
        final List<Seg> segments = new ArrayList<>();
        Usage usage = new Usage();
        long screenOnMs;
        int unlocks;
        long trackedMs;
        long focusMs;
        Seg focus;
        long firstUse;
        long lastUse;
        final LinkedHashMap<String, Long> appMs = new LinkedHashMap<>();
        final LinkedHashMap<String, Long> categoryMs = new LinkedHashMap<>();
        long[] hourMs = new long[24];
    }

    static final class AppTotal {
        String pkg = "";
        String label = "";
        long ms;
        long trackedMs;
    }

    private ScreenTimeLogic() {}

    static Day build(List<Ev> events, Usage usage, long dayStart, long dayEnd,
                     Map<String, String> labels) {
        Day day = new Day();
        day.usage = usage == null ? new Usage() : usage;
        day.segments.addAll(buildSegments(events, day.usage, dayStart, dayEnd, labels));

        for (Seg s : day.segments) {
            long ms = s.ms();
            day.trackedMs += ms;
            addTo(day.appMs, s.pkg, ms);
            addTo(day.categoryMs, s.category, ms);
            if (ms > day.focusMs) {
                day.focusMs = ms;
                day.focus = s;
            }
            day.firstUse = day.firstUse == 0 ? s.start : Math.min(day.firstUse, s.start);
            day.lastUse = Math.max(day.lastUse, s.end);
            addHours(day.hourMs, s.start, s.end);
        }

        // The Android API is the authority for screen-on time and unlocks when it
        // is available. The content timeline can only be a lower bound.
        day.screenOnMs = day.usage.screenOnMs > 0 ? day.usage.screenOnMs : day.trackedMs;
        day.unlocks = day.usage.unlocks;
        if (day.usage.hourSum() > 0) day.hourMs = day.usage.hourMs.clone();
        if (day.usage.firstUse > 0
                && (day.firstUse == 0 || day.usage.firstUse < day.firstUse)) {
            day.firstUse = day.usage.firstUse;
        }
        if (day.usage.lastUse > day.lastUse) day.lastUse = day.usage.lastUse;
        return day;
    }

    static List<Seg> buildSegments(List<Ev> events, Usage usage, long dayStart,
                                   long dayEnd, Map<String, String> labels) {
        List<Ev> evs = new ArrayList<>(events);
        evs.sort(Comparator.comparingLong(e -> e.ts));

        List<Seg> raw = new ArrayList<>();
        String pkg = null;
        String title = "";
        long start = 0;
        long last = 0;
        int frames = 0;

        for (Ev e : evs) {
            long ts = e.ts;
            // An explicit background/screen-off closes at its own timestamp even
            // after a quiet stretch (a 20-minute video is not "idle"). A *new*
            // app after the gap is the case the idle cutoff is for: the old app
            // was forgotten in the foreground, so stop crediting it.
            boolean closes = ("app_bg".equals(e.kind) || "screen_off".equals(e.kind)
                    || "lock".equals(e.kind))
                    && (pkg != null && (e.pkg.isEmpty() || e.pkg.equals(pkg)));
            if (pkg != null && ts - last > IDLE_GAP_MS && !closes) {
                close(raw, pkg, title, start, Math.min(last + IDLE_GAP_MS, dayEnd),
                        frames, "a11y");
                pkg = null;
                title = "";
                frames = 0;
            }
            switch (e.kind) {
                case "app_fg":
                case "window":
                    if (e.pkg.isEmpty()) break;
                    if (pkg != null && !pkg.equals(e.pkg)) {
                        close(raw, pkg, title, start, ts, frames, "a11y");
                        frames = 0;
                        title = "";
                        pkg = null;
                    }
                    if (pkg == null) {
                        pkg = e.pkg;
                        start = ts;
                    }
                    if (!e.title.isEmpty()) title = e.title;
                    last = Math.max(last, ts);
                    break;
                case "app_bg":
                case "screen_off":
                case "lock":
                    if (pkg != null) {
                        close(raw, pkg, title, start, ts, frames, "a11y");
                        pkg = null;
                        title = "";
                        frames = 0;
                    }
                    break;
                case "frame":
                    if (pkg != null) {
                        frames++;
                        last = Math.max(last, ts);
                    }
                    break;
                default:
                    if (pkg != null) last = Math.max(last, ts);
                    break;
            }
        }
        if (pkg != null) {
            long end = Math.min(dayEnd, Math.max(last, start) + IDLE_GAP_MS);
            close(raw, pkg, title, start, end, frames, "a11y");
        }

        if (raw.isEmpty() && usage != null && !usage.fg.isEmpty()) {
            for (int i = 0; i < usage.fg.size(); i++) {
                long[] iv = usage.fg.get(i);
                close(raw, usage.fgPkg.get(i), "", iv[0], iv[1], 0, "usage");
            }
        }

        for (Seg s : raw) {
            s.start = Math.max(s.start, dayStart);
            s.end = Math.min(s.end, dayEnd);
        }
        raw.removeIf(s -> s.end <= s.start);
        // Drop sub-10s flickers before merging, so a notification-shade flash
        // does not stop two same-app sessions from folding into one card.
        raw.removeIf(s -> s.end - s.start < MIN_SEGMENT_MS);

        // Dayflow folds neighbouring captures into one card; do the same when the
        // app is unchanged and the title still reads the same, or the gap is tiny.
        List<Seg> merged = new ArrayList<>();
        for (Seg s : raw) {
            Seg prev = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (prev != null && prev.pkg.equals(s.pkg)
                    && s.start - prev.end <= MERGE_GAP_MS
                    && (similarTitle(prev.title, s.title)
                        || s.start - prev.end <= 30_000L)) {
                prev.end = Math.max(prev.end, s.end);
                if (s.title.length() > prev.title.length()) prev.title = s.title;
                prev.frames += s.frames;
                if ("usage".equals(prev.source) && "a11y".equals(s.source)) {
                    prev.source = "a11y";
                }
            } else {
                merged.add(s);
            }
        }

        Map<String, List<Ev>> texts = new HashMap<>();
        for (Ev e : evs) {
            if (!e.text.isEmpty() && !e.pkg.isEmpty()) {
                texts.computeIfAbsent(e.pkg, k -> new ArrayList<>()).add(e);
            }
        }
        List<Seg> out = new ArrayList<>();
        for (Seg s : merged) {
            if (s.ms() < MIN_SEGMENT_MS) continue;
            s.app = labelOf(s.pkg, labels);
            List<String> lines = new ArrayList<>();
            for (Ev e : texts.getOrDefault(s.pkg, Collections.emptyList())) {
                if (e.ts >= s.start - 5_000L && e.ts <= s.end + 5_000L) {
                    lines.add(e.text);
                }
            }
            s.summary = summaryOf(lines, s.title, s.app);
            s.category = categoryFor(s.pkg, s.title + " " + s.summary);
            out.add(s);
        }
        return out;
    }

    private static void close(List<Seg> out, String pkg, String title, long start,
                              long end, int frames, String source) {
        if (pkg == null || pkg.isEmpty() || end <= start) return;
        Seg s = new Seg();
        s.pkg = pkg;
        s.title = title == null ? "" : title;
        s.start = start;
        s.end = end;
        s.frames = frames;
        s.source = source;
        out.add(s);
    }

    static String labelOf(String pkg, Map<String, String> labels) {
        if (labels != null) {
            String label = labels.get(pkg);
            if (label != null && !label.trim().isEmpty()) return label.trim();
        }
        if (pkg == null || pkg.isEmpty()) return "";
        int dot = pkg.lastIndexOf('.');
        String tail = dot >= 0 ? pkg.substring(dot + 1) : pkg;
        if (tail.isEmpty()) return pkg;
        return Character.toUpperCase(tail.charAt(0)) + tail.substring(1);
    }

    // ---- text summaries -----------------------------------------------------

    private static final Set<String> STATUS_WORDS = new HashSet<>(java.util.Arrays.asList(
            "wi-fi", "wifi", "bluetooth", "battery", "charging", "alarm", "vpn",
            "5g", "4g", "lte", "3g", "2g", "no service", "airplane mode",
            "无服务", "飞行模式", "静音", "振动"));

    private static final Set<String> UI_WORDS = new HashSet<>(java.util.Arrays.asList(
            "back", "more", "search", "cancel", "ok", "done", "send", "share",
            "menu", "home", "返回", "更多", "搜索", "取消", "确定", "完成",
            "发送", "分享", "菜单", "首页", "关闭", "打开"));

    static String summaryOf(List<String> snapshots, String title, String app) {
        LinkedHashMap<String, Integer> freq = new LinkedHashMap<>();
        LinkedHashMap<String, String> shown = new LinkedHashMap<>();
        for (String snapshot : snapshots) {
            if (snapshot == null) continue;
            for (String raw : snapshot.split("\n")) {
                String line = raw.trim().replaceAll("\\s+", " ");
                if (noise(line)) continue;
                String key = line.toLowerCase(Locale.ROOT);
                freq.merge(key, 1, Integer::sum);
                shown.putIfAbsent(key, line);
            }
        }
        List<Map.Entry<String, Integer>> ranked = new ArrayList<>(freq.entrySet());
        ranked.sort((a, b) -> Integer.compare(score(b), score(a)));

        LinkedHashSet<String> chosen = new LinkedHashSet<>();
        for (Map.Entry<String, Integer> e : ranked) {
            String line = shown.get(e.getKey());
            if (line == null) continue;
            if (line.equalsIgnoreCase(title) || line.equalsIgnoreCase(app)) continue;
            boolean dup = false;
            for (String have : chosen) {
                String a = have.toLowerCase(Locale.ROOT);
                String b = line.toLowerCase(Locale.ROOT);
                if (a.contains(b) || b.contains(a)) {
                    dup = true;
                    break;
                }
            }
            if (dup) continue;
            chosen.add(line);
            if (chosen.size() == 3) break;
        }
        String out = String.join(" · ", chosen);
        return out.length() > MAX_SUMMARY ? out.substring(0, MAX_SUMMARY - 1) + "…" : out;
    }

    private static int score(Map.Entry<String, Integer> e) {
        String line = e.getKey();
        return e.getValue() * 100 + Math.min(line.length(), 60);
    }

    private static boolean noise(String line) {
        if (line.length() < 4 || line.length() > 100) return true;
        if (line.matches("^\\d{1,2}:\\d{2}(\\s*[APap][Mm])?$")) return true;
        if (line.matches("^\\d{1,3}%$")) return true;
        if (line.matches("^[\\p{Punct}\\p{S}\\s]+$")) return true;
        String low = line.toLowerCase(Locale.ROOT);
        if (STATUS_WORDS.contains(low) || UI_WORDS.contains(low)) return true;
        return low.matches("^https?://\\S+$");
    }

    // ---- title similarity ---------------------------------------------------

    static boolean similarTitle(String a, String b) {
        String x = norm(a);
        String y = norm(b);
        if (x.isEmpty() || y.isEmpty()) return true;
        if (x.equals(y) || x.contains(y) || y.contains(x)) return true;
        Set<String> ta = tokens(x);
        Set<String> tb = tokens(y);
        if (ta.isEmpty() || tb.isEmpty()) return false;
        int inter = 0;
        for (String t : ta) if (tb.contains(t)) inter++;
        double union = ta.size() + tb.size() - inter;
        return union > 0 && inter / union >= 0.5;
    }

    private static String norm(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Punct}\\p{S}]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static Set<String> tokens(String s) {
        Set<String> out = new HashSet<>();
        String compact = s.replace(" ", "");
        boolean cjk = compact.matches(".*[\\u3400-\\u9fff].*");
        if (cjk) {
            for (int i = 0; i + 1 < compact.length(); i++) {
                out.add(compact.substring(i, i + 2));
            }
            return out;
        }
        for (String w : s.split(" ")) {
            if (w.length() >= 2) out.add(w);
        }
        return out;
    }

    // ---- categories ---------------------------------------------------------

    private static final String[] SYSTEM = {
            "com.android.systemui", "com.android.launcher", "com.android.settings",
            "com.google.android.permissioncontroller", "com.android.permissioncontroller",
            "com.android.packageinstaller", "ai.onezion.phoneclip"};

    private static final String[] COMMUNICATION = {
            "com.tencent.mm", "com.whatsapp", "org.telegram", "com.tencent.mobileqq",
            "com.android.mms", "com.google.android.apps.messaging", "com.slack",
            "com.discord", "com.microsoft.teams", "com.larksuite", "com.alibaba.android.rimet",
            "com.tencent.wework", "com.google.android.gm", "com.microsoft.office.outlook",
            "com.android.email", "com.yahoo.mobile.client.android.mail"};

    private static final String[] SOCIAL = {
            "com.sina.weibo", "com.xingin.xhs", "com.instagram.android", "com.facebook.katana",
            "com.twitter.android", "com.zhiliaoapp.musically", "com.ss.android.ugc.aweme",
            "com.reddit.frontpage", "com.snapchat.android", "com.linkedin.android",
            "com.threads"};

    private static final String[] VIDEO = {
            "com.google.android.youtube", "tv.danmaku.bili", "com.netflix.mediaclient",
            "com.qiyi.video", "com.youku.phone", "com.tencent.qqlive", "com.hunantv.imgo.activity",
            "com.amazon.avod.thirdpartyclient", "com.disney.disneyplus", "com.twitch.android.app",
            "com.google.android.apps.youtube.music"};

    private static final String[] MUSIC = {
            "com.spotify.music", "com.netease.cloudmusic", "com.tencent.qqmusic",
            "com.apple.android.music", "com.kugou.android", "com.kuwo.player"};

    private static final String[] WORK = {
            "notion.id", "com.github.android", "com.gitlab", "com.atlassian.jira",
            "com.microsoft.office.word", "com.microsoft.office.excel",
            "com.microsoft.office.powerpoint", "com.google.android.apps.docs",
            "com.google.android.apps.docs.editors.docs",
            "com.google.android.apps.docs.editors.sheets",
            "com.google.android.apps.docs.editors.slides", "cn.wps.moffice_eng",
            "com.termux", "com.zoom.us", "com.microsoft.vscode"};

    private static final String[] READING = {
            "com.tencent.weread", "com.amazon.kindle", "com.zhihu.android",
            "org.wikipedia", "com.medium.reader", "com.pocket"};

    private static final String[] BROWSING = {
            "com.android.chrome", "org.mozilla.firefox", "com.microsoft.emmx",
            "com.brave.browser", "com.opera.browser", "com.quark.browser",
            "com.UCMobile", "com.sec.android.app.sbrowser", "com.vivaldi.browser",
            "com.apple.mobilesafari"};

    private static final String[] GAMES = {
            "com.miHoYo", "com.tencent.tmgp", "com.netease.g", "com.supercell",
            "com.roblox.client", "com.epicgames"};

    static String categoryFor(String pkg, String text) {
        String p = pkg == null ? "" : pkg;
        String t = text == null ? "" : text.toLowerCase(Locale.ROOT);
        if (containsAny(p, SYSTEM)) return "system";
        if (containsAny(p, COMMUNICATION)) return "communication";
        if (containsAny(p, SOCIAL)) return "social";
        if (containsAny(p, VIDEO)) return "video";
        if (containsAny(p, MUSIC)) return "music";
        if (containsAny(p, WORK)) return "work";
        if (containsAny(p, READING)) return "reading";
        if (containsAny(p, GAMES)) return "games";
        if (containsAny(p, BROWSING)) {
            if (mentions(t, "youtube", "bilibili", "netflix", "视频", "直播")) return "video";
            if (mentions(t, "github", "pull request", "merge request", "notion",
                    "google docs", "jira")) return "work";
            if (mentions(t, "instagram", "twitter", "weibo", "xiaohongshu", "小红书")) {
                return "social";
            }
            return "browsing";
        }
        if (mentions(t, "youtube", "bilibili", "netflix", "抖音", "快手", "视频号")) {
            return "video";
        }
        if (mentions(t, "wechat", "whatsapp", "telegram", "微信", "聊天")) {
            return "communication";
        }
        if (mentions(t, "github", "pull request", "notion", "文档", "表格", "会议")) {
            return "work";
        }
        if (mentions(t, "instagram", "twitter", "weibo", "小红书", "朋友圈")) return "social";
        return "other";
    }

    private static boolean containsAny(String pkg, String[] prefixes) {
        for (String p : prefixes) {
            if (pkg.equals(p) || pkg.startsWith(p + ".") || pkg.contains(p)) return true;
        }
        return false;
    }

    private static boolean mentions(String text, String... words) {
        for (String w : words) if (text.contains(w)) return true;
        return false;
    }

    // ---- time helpers -------------------------------------------------------

    static String dayKey(long ts) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US)
                .format(new Date(ts));
    }

    static String today() {
        return dayKey(System.currentTimeMillis());
    }

    /** Local midnight for a yyyy-MM-dd key; today's midnight when unparseable. */
    static long startOf(String date) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            f.setLenient(false);
            Date d = f.parse(date);
            Calendar c = Calendar.getInstance();
            c.setTime(d);
            c.set(Calendar.HOUR_OF_DAY, 0);
            c.set(Calendar.MINUTE, 0);
            c.set(Calendar.SECOND, 0);
            c.set(Calendar.MILLISECOND, 0);
            return c.getTimeInMillis();
        } catch (Exception e) {
            Calendar c = Calendar.getInstance();
            c.set(Calendar.HOUR_OF_DAY, 0);
            c.set(Calendar.MINUTE, 0);
            c.set(Calendar.SECOND, 0);
            c.set(Calendar.MILLISECOND, 0);
            return c.getTimeInMillis();
        }
    }

    static long nextDayStart(long start) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(start);
        c.add(Calendar.DAY_OF_YEAR, 1);
        return c.getTimeInMillis();
    }

    static void addHours(long[] hours, long start, long end) {
        long cur = Math.max(0, start);
        while (cur < end) {
            Calendar c = Calendar.getInstance();
            c.setTimeInMillis(cur);
            int h = c.get(Calendar.HOUR_OF_DAY);
            c.set(Calendar.MINUTE, 0);
            c.set(Calendar.SECOND, 0);
            c.set(Calendar.MILLISECOND, 0);
            long next = c.getTimeInMillis() + 3_600_000L;
            if (next <= cur) next = cur + 3_600_000L;
            long part = Math.min(end, next);
            hours[h % 24] += part - cur;
            cur = part;
        }
    }

    static long overlap(long aStart, long aEnd, long bStart, long bEnd) {
        long start = Math.max(aStart, bStart);
        long end = Math.min(aEnd, bEnd);
        return Math.max(0, end - start);
    }

    /**
     * Absolute disk budget: sizes are oldest-first, the return value is how
     * many of the oldest entries must be dropped to get at or below budget.
     */
    static int dropOldest(long[] sizes, long budget) {
        long total = 0;
        for (long s : sizes) total += Math.max(0, s);
        int drop = 0;
        while (total > budget && drop < sizes.length) {
            total -= Math.max(0, sizes[drop]);
            drop++;
        }
        return drop;
    }

    static String fmtDuration(long ms) {
        if (ms <= 0) return "0m";
        if (ms < 60_000L) return "<1m";
        long minutes = ms / 60_000L;
        if (minutes < 60) return minutes + "m";
        long h = minutes / 60;
        long m = minutes % 60;
        return m == 0 ? h + "h" : h + "h" + String.format(Locale.US, "%02dm", m);
    }

    static List<AppTotal> appTotals(Day day, Map<String, String> labels, int limit) {
        LinkedHashMap<String, AppTotal> map = new LinkedHashMap<>();
        for (Map.Entry<String, Long> e : day.usage.appMs.entrySet()) {
            AppTotal t = map.computeIfAbsent(e.getKey(), k -> new AppTotal());
            t.pkg = e.getKey();
            t.ms = e.getValue();
        }
        for (Map.Entry<String, Long> e : day.appMs.entrySet()) {
            AppTotal t = map.computeIfAbsent(e.getKey(), k -> new AppTotal());
            t.pkg = e.getKey();
            t.trackedMs = e.getValue();
        }
        List<AppTotal> out = new ArrayList<>(map.values());
        for (AppTotal t : out) t.label = labelOf(t.pkg, labels);
        out.removeIf(t -> "system".equals(categoryFor(t.pkg, "")));
        out.sort((a, b) -> Long.compare(Math.max(b.ms, b.trackedMs),
                Math.max(a.ms, a.trackedMs)));
        if (out.size() > limit) return new ArrayList<>(out.subList(0, limit));
        return out;
    }

    private static void addTo(LinkedHashMap<String, Long> map, String key, long ms) {
        if (key == null || key.isEmpty()) return;
        map.merge(key, ms, Long::sum);
    }
}
