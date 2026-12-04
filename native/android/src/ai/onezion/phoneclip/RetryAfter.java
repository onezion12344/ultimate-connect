package ai.onezion.phoneclip;

import java.util.Map;

/**
 * Pure 429 backoff policy.
 *
 * The Mac relay and OpenAI-compatible endpoints may answer 429 with either
 *   Retry-After: 7              (seconds)
 *   x-ratelimit-reset-requests: 2.5s / 1m3s   (Go duration)
 * Values are clamped to 2-60 s, defaulting to 10 s. A 429 wait does not consume
 * the normal x2 retry budget, but one segment may wait at most 10 minutes in
 * total rate-limit sleeps; the next wait that would exceed that is refused.
 */
final class RetryAfter {
    static final long DEFAULT_MS = 10_000;
    static final long MIN_MS = 2_000;
    static final long MAX_MS = 60_000;
    static final long MAX_TOTAL_MS = 600_000;

    private RetryAfter() {}

    static long delayMs(Map<String, String> headers) {
        long ms = parseSeconds(header(headers, "Retry-After"));
        if (ms < 0) ms = parseDuration(header(headers, "x-ratelimit-reset-requests"));
        if (ms < 0) ms = DEFAULT_MS;
        return Math.max(MIN_MS, Math.min(MAX_MS, ms));
    }

    /** Plain seconds (integer or decimal); -1 when absent/invalid. */
    static long parseSeconds(String value) {
        if (value == null) return -1;
        String v = value.trim();
        if (v.isEmpty()) return -1;
        try {
            double seconds = Double.parseDouble(v);
            if (seconds < 0 || Double.isNaN(seconds) || Double.isInfinite(seconds)) return -1;
            return Math.round(seconds * 1000.0);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Go-style duration: 500ms, 2.5s, 1m3s, 1h2m3s; -1 when invalid. */
    static long parseDuration(String value) {
        if (value == null) return -1;
        String v = value.trim();
        if (v.isEmpty()) return -1;
        double totalMs = 0;
        int i = 0;
        boolean any = false;
        while (i < v.length()) {
            int numberStart = i;
            while (i < v.length()
                    && (Character.isDigit(v.charAt(i)) || v.charAt(i) == '.')) {
                i++;
            }
            if (i == numberStart) return -1;
            final double number;
            try {
                number = Double.parseDouble(v.substring(numberStart, i));
            } catch (NumberFormatException e) {
                return -1;
            }
            int unitStart = i;
            while (i < v.length()
                    && !Character.isDigit(v.charAt(i)) && v.charAt(i) != '.') {
                i++;
            }
            String unit = v.substring(unitStart, i);
            double multiplier;
            switch (unit) {
                case "h": multiplier = 3_600_000; break;
                case "m": multiplier = 60_000; break;
                case "s": multiplier = 1_000; break;
                case "ms": multiplier = 1; break;
                case "us":
                case "µs": multiplier = 0.001; break;
                case "ns": multiplier = 0.000001; break;
                default: return -1;
            }
            totalMs += number * multiplier;
            any = true;
        }
        return any ? Math.round(totalMs) : -1;
    }

    private static String header(Map<String, String> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                return e.getValue();
            }
        }
        return null;
    }

    /** Per-segment rate-limit waiting budget. */
    static final class Budget {
        private long waitedMs;

        synchronized boolean allow(long delayMs) {
            if (delayMs <= 0) return true;
            if (waitedMs + delayMs > MAX_TOTAL_MS) return false;
            waitedMs += delayMs;
            return true;
        }

        synchronized long waitedMs() {
            return waitedMs;
        }
    }
}
