package ai.onezion.phoneclip;

import java.util.HashMap;
import java.util.Map;

/**
 * Process-level idempotency for the asynchronous share-to-job start (R6).
 *
 * A configuration change can destroy and recreate TranscribeActivity between
 * the trusted source probe and the bind of the started job. The launch intent
 * survives the recreation, so the new instance runs the same flow again; before
 * this ledger existed, both instances started a job for the same source and the
 * file was uploaded twice (two records, duplicate provider cost). The launch
 * token is per process, so the duplicate window is entirely in-process.
 *
 * The key is the source Uri plus the launch token: the first instance claims
 * it, later instances see PENDING while its start worker runs, then JOB once
 * the id exists, and attach instead of starting again. {@code since}-style
 * timestamps are deliberately absent — an entry lives only while the start is
 * in flight, until an Activity binds the job, or until the job finishes.
 *
 * Pure Java (no Android imports) so the decision rules are host-tested.
 */
final class StartLedger {
    /** One claim/lookup outcome for a start key. */
    static final class Claim {
        /** This caller now owns the start and must run it. */
        static final int OWNER = 0;
        /** An earlier instance's start worker is still running; wait for it. */
        static final int PENDING = 1;
        /** A job id was recorded for the key; attach to that job. */
        static final int JOB = 2;
        /** The earlier start failed; {@link #error} carries its reason. */
        static final int FAILED = 3;
        /** No entry exists (lookup only). */
        static final int NONE = 4;

        final int kind;
        final String jobId;
        final String error;

        private Claim(int kind, String jobId, String error) {
            this.kind = kind;
            this.jobId = jobId;
            this.error = error;
        }
    }

    private static final class Entry {
        String jobId;
        String error;
    }

    private final Map<String, Entry> entries = new HashMap<>();

    /**
     * Key identity: the source Uri plus the launch token, never one alone.
     * A share and a picker of the same file differ by token, so they do not
     * deduplicate each other; a null source has no key and is never deduped.
     */
    static String keyOf(String uri, String launchToken) {
        if (uri == null) return null;
        return uri + "\n" + (launchToken == null ? "" : launchToken);
    }

    /**
     * Claim the key for a start. Returns OWNER only for the first caller (or a
     * keyless start); otherwise describes the start that already exists.
     */
    synchronized Claim claim(String key) {
        if (key == null) return new Claim(Claim.OWNER, null, null);
        Entry e = entries.get(key);
        if (e == null) {
            entries.put(key, new Entry());
            return new Claim(Claim.OWNER, null, null);
        }
        if (e.error != null) return new Claim(Claim.FAILED, null, e.error);
        if (e.jobId != null) return new Claim(Claim.JOB, e.jobId, null);
        return new Claim(Claim.PENDING, null, null);
    }

    /** The current state without claiming; used by the waiting poll. */
    synchronized Claim lookup(String key) {
        if (key == null) return new Claim(Claim.NONE, null, null);
        Entry e = entries.get(key);
        if (e == null) return new Claim(Claim.NONE, null, null);
        if (e.error != null) return new Claim(Claim.FAILED, null, e.error);
        if (e.jobId != null) return new Claim(Claim.JOB, e.jobId, null);
        return new Claim(Claim.PENDING, null, null);
    }

    /** The worker created the job; a recreated Activity attaches to it. */
    synchronized void started(String key, String jobId) {
        if (key == null || jobId == null) return;
        Entry e = entries.get(key);
        if (e == null) entries.put(key, e = new Entry());
        e.jobId = jobId;
        e.error = null;
    }

    /** The worker failed before a job existed; waiters surface the reason. */
    synchronized void failed(String key, String error) {
        if (key == null) return;
        Entry e = entries.get(key);
        if (e == null) entries.put(key, e = new Entry());
        e.jobId = null;
        e.error = error == null ? "" : error;
    }

    /** The key no longer needs deduplication (a job was bound, or error shown). */
    synchronized void clear(String key) {
        if (key != null) entries.remove(key);
    }

    /** Clear only if the recorded job is still the one that finished. */
    synchronized void clearIf(String key, String jobId) {
        if (key == null || jobId == null) return;
        Entry e = entries.get(key);
        if (e != null && jobId.equals(e.jobId)) entries.remove(key);
    }
}
