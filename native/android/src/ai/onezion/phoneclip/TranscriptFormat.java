package ai.onezion.phoneclip;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Pure merge/format logic for segment results: ordering, timestamps, the
 * plain-text export, the live annotated view and the failed-range summary.
 * No android.*, no org.json.
 *
 * A chunk (segment) may carry sub-segments (sentence-level pieces returned by
 * verbose_json providers). When present, exports use the sub-segment stamps;
 * otherwise the chunk itself is one line.
 */
final class TranscriptFormat {
    private TranscriptFormat() {}

    /** Sentence-level piece of a chunk, stored with absolute source timestamps. */
    static final class Sub {
        final long startMs;
        final long endMs;
        final String text;

        Sub(long startMs, long endMs, String text) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.text = text;
        }
    }

    /** One chunk as stored and shown. status: pending | done | failed. */
    static final class Segment {
        final int i;
        final long startMs;
        final long endMs;
        final String status;
        final String text;
        final List<Sub> subs;

        Segment(int i, long startMs, long endMs, String status, String text) {
            this(i, startMs, endMs, status, text, Collections.emptyList());
        }

        Segment(int i, long startMs, long endMs, String status, String text,
                List<Sub> subs) {
            this.i = i;
            this.startMs = startMs;
            this.endMs = endMs;
            this.status = status == null ? "pending" : status;
            this.text = text;
            this.subs = subs == null ? Collections.emptyList() : subs;
        }
    }

    /** mm:ss, or h:mm:ss once the source reaches an hour. */
    static String stamp(long ms) {
        long totalSeconds = Math.max(0, ms) / 1000;
        long h = totalSeconds / 3600;
        long m = (totalSeconds / 60) % 60;
        long s = totalSeconds % 60;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    /** Stable source order: by start time, then segment index. */
    static List<Segment> ordered(List<Segment> in) {
        List<Segment> out = new ArrayList<>(in);
        Collections.sort(out, (a, b) -> {
            int byStart = Long.compare(a.startMs, b.startMs);
            return byStart != 0 ? byStart : Integer.compare(a.i, b.i);
        });
        return out;
    }

    /** Clean export: done segments only, one stamped line per sub-segment. */
    static String plainText(List<Segment> in) {
        StringBuilder b = new StringBuilder();
        for (Segment s : ordered(in)) {
            if (!"done".equals(s.status)) continue;
            appendDone(b, s);
        }
        return b.toString();
    }

    /** Live view: failed segments stay visible, flagged with their range. */
    static String annotatedText(List<Segment> in) {
        StringBuilder b = new StringBuilder();
        for (Segment s : ordered(in)) {
            if ("done".equals(s.status)) {
                appendDone(b, s);
            } else if ("failed".equals(s.status)) {
                appendLine(b, s.startMs, "（转写失败）");
            }
        }
        return b.toString();
    }

    /**
     * Job status derived from segment outcomes.
     *
     * @param pending    segments not resolved yet
     * @param decodeDone the decoder reached EOF
     */
    static String statusFor(int done, int failed, int pending, boolean decodeDone) {
        if (!decodeDone || pending > 0) return "running";
        if (failed == 0) return done > 0 ? "done" : "failed";
        return done > 0 ? "partial" : "failed";
    }

    /** "00:55–01:55, 02:10–02:40" for a partial result; empty when none failed. */
    static String failedRanges(List<Segment> in) {
        StringBuilder b = new StringBuilder();
        for (Segment s : ordered(in)) {
            if (!"failed".equals(s.status)) continue;
            if (b.length() > 0) b.append(", ");
            b.append(stamp(s.startMs)).append('–').append(stamp(s.endMs));
        }
        return b.toString();
    }

    private static void appendDone(StringBuilder b, Segment s) {
        if (!s.subs.isEmpty()) {
            for (Sub sub : s.subs) {
                if (sub.text == null || sub.text.isEmpty()) continue;
                appendLine(b, sub.startMs, sub.text);
            }
        } else if (s.text != null && !s.text.isEmpty()) {
            appendLine(b, s.startMs, s.text);
        }
    }

    private static void appendLine(StringBuilder b, long ms, String text) {
        if (b.length() > 0) b.append('\n');
        b.append('[').append(stamp(ms)).append("] ").append(text);
    }
}
