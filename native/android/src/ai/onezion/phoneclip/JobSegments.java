package ai.onezion.phoneclip;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure segment state machine of one transcription job (no android.*).
 *
 * A segment is pending until its upload resolves it to done or failed. The
 * invariant that keeps a job from hanging in {@code running}: once the decode
 * pass is over, no new chunk file can appear, so any segment that is still
 * pending without a chunk file is failed by {@link #failStranded()}. That
 * covers a retry whose source can no longer be opened (share grant gone,
 * process restarted), a decode error mid-file, and a retry range the decoder
 * did not reproduce.
 *
 * Not thread-safe: {@link TranscribeJob} calls every method under its lock.
 */
final class JobSegments {
    static final String PENDING = "pending";
    static final String DONE = "done";
    static final String FAILED = "failed";
    static final String PARTIAL = "partial";

    static final class Seg {
        final int i;
        final long startMs;
        final long endMs;
        volatile String status = PENDING;
        volatile String text;
        volatile List<TranscriptFormat.Sub> subs = Collections.emptyList();
        RetryAfter.Budget rateBudget = new RetryAfter.Budget();
        /** Chunk on disk; non-null from materialization until the upload resolves. */
        File file;
        boolean slotHeld;

        Seg(int i, long startMs, long endMs) {
            this.i = i;
            this.startMs = startMs;
            this.endMs = endMs;
        }
    }

    private final List<Seg> list = new ArrayList<>();

    List<Seg> all() {
        return list;
    }

    int size() {
        return list.size();
    }

    Seg add(int i, long startMs, long endMs) {
        Seg s = new Seg(i, startMs, endMs);
        list.add(s);
        return s;
    }

    Seg at(int i) {
        for (Seg s : list) if (s.i == i) return s;
        return null;
    }

    int count(String status) {
        int n = 0;
        for (Seg s : list) if (status.equals(s.status)) n++;
        return n;
    }

    /** Live "重试失败段": failed -> pending with a fresh 429 budget; returns the indices. */
    Set<Integer> resetForRetry() {
        Set<Integer> retry = new HashSet<>();
        for (Seg s : list) {
            if (FAILED.equals(s.status)) {
                s.status = PENDING;
                s.text = null;
                s.subs = Collections.emptyList();
                s.rateBudget = new RetryAfter.Budget();
                retry.add(s.i);
            }
        }
        return retry;
    }

    /**
     * Rebuilds the segments of a stored record. Done segments keep their text;
     * every other segment (failed, or left pending by a killed run) is retried.
     */
    Set<Integer> restore(List<TranscriptFormat.Segment> stored) {
        Set<Integer> retry = new HashSet<>();
        for (TranscriptFormat.Segment s : stored) {
            Seg seg = add(s.i, s.startMs, s.endMs);
            if (DONE.equals(s.status)) {
                seg.status = DONE;
                seg.text = s.text;
                seg.subs = s.subs;
            } else {
                retry.add(s.i);
            }
        }
        return retry;
    }

    /**
     * The segment a re-decoded chunk belongs to, or null. Matching needs both
     * the index and the exact stored range, so a different segmentation (other
     * plan, older build, changed file) can never attach text to the wrong time.
     */
    Seg retryTarget(Set<Integer> retry, int index, long startMs, long endMs) {
        if (retry == null || !retry.contains(index)) return null;
        Seg s = at(index);
        if (s == null || s.startMs != startMs || s.endMs != endMs) return null;
        if (!PENDING.equals(s.status) || s.file != null) return null;
        return s;
    }

    /** Fails every segment that is pending without a chunk file; returns how many. */
    int failStranded() {
        int n = 0;
        for (Seg s : list) {
            if (PENDING.equals(s.status) && s.file == null) {
                s.status = FAILED;
                n++;
            }
        }
        return n;
    }

    /**
     * null while work remains (decode open, an upload in flight, or a pending
     * segment); otherwise done, partial, or failed.
     */
    String terminalStatus(boolean decodeDone, int pendingUploads, boolean hasError) {
        if (!decodeDone || pendingUploads != 0) return null;
        int done = 0;
        int failed = 0;
        for (Seg s : list) {
            if (DONE.equals(s.status)) done++;
            else if (FAILED.equals(s.status)) failed++;
            else return null;
        }
        if (done == 0) return FAILED;
        if (failed > 0 || hasError) return PARTIAL;
        return DONE;
    }
}
