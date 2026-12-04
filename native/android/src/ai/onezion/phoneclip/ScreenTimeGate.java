package ai.onezion.phoneclip;

/**
 * A generation counter for the screen-time plugin. Writers capture the
 * generation when they are queued and must re-check it — together with live
 * consent — immediately before touching the store. clear() invalidates every
 * in-flight write, so a queued frame or a late OCR callback cannot resurrect
 * content the owner just deleted or paused.
 *
 * Pure Java on purpose: the host test suite exercises the invalidation rule.
 */
final class ScreenTimeGate {
    private long generation;

    synchronized long generation() {
        return generation;
    }

    synchronized void invalidate() {
        generation++;
    }

    synchronized boolean valid(long captured, boolean consent) {
        return consent && captured == generation;
    }
}
