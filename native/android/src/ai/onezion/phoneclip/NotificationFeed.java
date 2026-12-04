package ai.onezion.phoneclip;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Bounded in-memory ring of recent notifications, plus the filter that decides
 * what may enter it. Pure Java (no android.* imports) so the rules run on the
 * host JVM.
 *
 * Nothing here logs, writes to disk or sends anything. The ring lives and dies
 * with the process.
 */
final class NotificationFeed {
    static final int MAX_ENTRIES = 50;
    static final int MAX_TITLE = 80;
    static final int MAX_TEXT = 200;
    static final String OWN_PACKAGE = "ai.onezion.phoneclip";

    /** Messaging and social apps that are not caught by SmsCode.isMessaging. */
    private static final String[] CHAT_PACKAGES = {
            "com.tencent.mm", "com.tencent.mobileqq", "org.telegram.messenger",
            "com.whatsapp", "com.discord", "jp.naver.line.android", "com.facebook.orca",
    };

    static final class Entry {
        final String pkg;
        final String app;
        /** Null for messaging and social apps. */
        final String title;
        /** Null for messaging and social apps. */
        final String text;
        /** Epoch milliseconds. */
        final long at;

        Entry(String pkg, String app, String title, String text, long at) {
            this.pkg = pkg;
            this.app = app;
            this.title = title;
            this.text = text;
            this.at = at;
        }
    }

    private static final NotificationFeed SHARED = new NotificationFeed();

    /** The process-wide feed written by the listener and read by the MCP tool. */
    static NotificationFeed shared() {
        return SHARED;
    }

    private final ArrayList<Entry> ring = new ArrayList<>();

    /**
     * Apply the admission rules in order. Returns null when the notification
     * must be dropped.
     */
    static Entry admit(String pkg, String appLabel, String title, String text,
                       long postedAtMs, boolean ongoing) {
        // a. system, ongoing and our own notifications
        if (ongoing || pkg == null) return null;
        if (pkg.equals(OWN_PACKAGE) || pkg.startsWith("android")
                || pkg.startsWith("com.android.systemui")) {
            return null;
        }
        // b. a verification code drops the whole entry
        String t = title == null ? "" : title;
        String x = text == null ? "" : text;
        if (SmsCode.isVerification(t + "\n" + x)) return null;

        String app = appLabel == null || appLabel.isEmpty() ? pkg : appLabel;
        // c. messaging and social apps keep only app, package and time
        if (isChat(pkg)) return new Entry(pkg, app, null, null, postedAtMs);

        // d. cap and mask. Mask first so a cut can never leave a digit run
        // of 4+ digits half-visible.
        return new Entry(pkg, app, cap(mask(t), MAX_TITLE), cap(mask(x), MAX_TEXT),
                postedAtMs);
    }

    private static boolean isChat(String pkg) {
        if (SmsCode.isMessaging(pkg)) return true;
        for (String p : CHAT_PACKAGES) {
            if (p.equals(pkg)) return true;
        }
        return false;
    }

    private static String mask(String s) {
        return s.replaceAll("\\d{4,}", "####");
    }

    private static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** Add an admitted entry; the oldest one falls out beyond 50. Null is ignored. */
    synchronized void add(Entry e) {
        if (e == null) return;
        ring.add(e);
        while (ring.size() > MAX_ENTRIES) ring.remove(0);
    }

    /** Newest first. {@code limit} is clamped to 1..50. */
    synchronized List<Entry> recent(int limit) {
        int n = Math.max(1, Math.min(MAX_ENTRIES, limit));
        List<Entry> out = new ArrayList<>(Math.min(n, ring.size()));
        for (int i = ring.size() - 1; i >= 0 && out.size() < n; i--) out.add(ring.get(i));
        return Collections.unmodifiableList(out);
    }

    synchronized void clear() {
        ring.clear();
    }
}
