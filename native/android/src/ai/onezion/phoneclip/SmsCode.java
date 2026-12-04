package ai.onezion.phoneclip;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stateless verification-code rules. The notification text never leaves this
 * call: no logging, no storage, no exception messages carrying text.
 *
 * The rest of the feature (listener, store, Mac vault) reuses these predicates
 * so the allow/deny rules stay on the host-testable side.
 */
final class SmsCode {
    /** A standalone 4-8 digit run; the lookarounds keep 9+ digit runs out. */
    private static final Pattern CODE = Pattern.compile("(?<!\\d)(\\d{4,8})(?!\\d)");
    private static final Pattern SHAPE = Pattern.compile("\\d{4,8}");

    private static final String[] KEYWORDS = {
            "验证码", "校验码", "动态码", "确认码", "安全码", "登录码", "激活码",
            "verification code", "security code", "one-time code", "one time code",
            "passcode", "otp", "code is", "code:",
    };

    /** Same-code notifications inside this window are one message, not two. */
    static final long DEDUPE_SECONDS = 60;

    private SmsCode() {}

    /**
     * First 4-8 digit run within 60 chars after a keyword; only when that
     * window has none does it fall back to the 40 chars before the keyword.
     * After-keyword precedence matters on the canonical bank-SMS shape
     * (尾号1234 ... 验证码为5678), where "1234" must not win. Runs touching an
     * ASCII letter or joined into a hyphenated number fragment are rejected.
     */
    static String extract(String text) {
        if (text == null || text.isEmpty()) return null;
        String lower = text.toLowerCase(Locale.US);
        for (String keyword : KEYWORDS) {
            int at = lower.indexOf(keyword);
            while (at >= 0) {
                int keywordEnd = at + keyword.length();
                String after = firstCode(text, keywordEnd,
                        Math.min(text.length(), keywordEnd + 60));
                if (after != null) return after;
                String before = firstCode(text, Math.max(0, at - 40), at);
                if (before != null) return before;
                at = lower.indexOf(keyword, at + 1);
            }
        }
        return null;
    }

    /**
     * True when this notification/message carries a verification code. Any
     * feed or export MUST use this to exclude the whole message: OTP
     * handling stays inside the app.
     */
    static boolean isVerification(String text) {
        return extract(text) != null;
    }

    /**
     * First candidate fully inside [from, to). Matching runs on the full text
     * (not a substring) keeps the digit lookarounds honest at window edges:
     * a window boundary cannot turn a 9-digit run into a fake 8-digit code.
     */
    private static String firstCode(String text, int from, int to) {
        Matcher m = CODE.matcher(text);
        while (m.find()) {
            int start = m.start(1);
            if (start < from) continue;
            if (m.end(1) > to) return null;
            if (isFragment(text, start, m.end(1))) continue;
            return m.group(1);
        }
        return null;
    }

    /** A code-like run, or something embedded in a letter or hyphenated number. */
    private static boolean isFragment(String text, int start, int end) {
        if (start > 0 && isAsciiLetter(text.charAt(start - 1))) return true;
        if (end < text.length() && isAsciiLetter(text.charAt(end))) return true;
        // A '-' with digits on the other side means a fragment of e.g.
        // 400-123-4567 or 2026-12-02, not a verification code.
        if (start > 1 && text.charAt(start - 1) == '-'
                && isAsciiDigit(text.charAt(start - 2))) return true;
        if (end + 1 < text.length() && text.charAt(end) == '-'
                && isAsciiDigit(text.charAt(end + 1))) return true;
        return false;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /** Shape guard for any code crossing a boundary: exactly 4-8 ASCII digits. */
    static boolean isCode(String s) {
        return s != null && SHAPE.matcher(s).matches();
    }

    /**
     * Sender allowlist. `com.android.shell` is included so the adb-driven
     * self-test can post a fake SMS; no real messaging flow depends on it.
     */
    static boolean isMessaging(String pkg) {
        if (pkg == null) return false;
        return pkg.contains("sms") || pkg.contains("mms") || pkg.contains("messaging")
                || pkg.contains("message") || pkg.equals("com.android.shell")
                || pkg.equals("com.google.android.apps.messaging");
    }

    /**
     * Expiry window (seconds): an entry is still usable while
     * {@code at >= now - maxAge}. Mirrors CodeVault.latest's cutoff.
     */
    static boolean isFresh(long at, long now, long maxAge) {
        return at >= now - maxAge;
    }

    /**
     * Dedupe rule (seconds): the same code seen again inside
     * {@link #DEDUPE_SECONDS} is the same notification. Mirrors CodeStore.add.
     */
    static boolean isDuplicate(String code, long at, String prevCode, long prevAt) {
        return code != null && code.equals(prevCode) && at - prevAt < DEDUPE_SECONDS;
    }
}
