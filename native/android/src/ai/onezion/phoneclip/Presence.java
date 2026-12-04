package ai.onezion.phoneclip;

/**
 * Owner-presence state machine: busy = screen interactive AND keyguard not
 * locked; anything else is idle.
 *
 * Pure Java on purpose (no Android imports) so the state-change, since and
 * last-sent rules are host-tested. The Ace ANR evidence is why presence is
 * sampled rather than received: a frozen process (ColorOS Hans freezer) still
 * receives SCREEN_ON / SCREEN_OFF broadcasts and is killed by the ANR dialog
 * for each one, even when the handler does nothing.
 *
 * {@code since} is the first observation of the CURRENT state, not the latest
 * sample. {@code markSent} records the pair an outgoing heartbeat carried, so
 * the 60 s sampler only sends an immediate heartbeat for a state change that
 * has not already gone out with a regular heartbeat.
 */
final class Presence {
    static final String BUSY = "busy";
    static final String IDLE = "idle";

    private String state = "";
    private long since;
    private String sentState = "";

    /** Pure state rule: screen on + unlocked = busy, else idle. */
    static String stateOf(boolean interactive, boolean keyguardLocked) {
        return (interactive && !keyguardLocked) ? BUSY : IDLE;
    }

    /**
     * Sample the current inputs and return {@code {state, since}}.
     * A state change restamps {@code since} with the observation time; repeated
     * samples of the same state keep the first stamp.
     */
    synchronized String[] sample(boolean interactive, boolean keyguardLocked, long nowSec) {
        String next = stateOf(interactive, keyguardLocked);
        if (!next.equals(state)) {
            state = next;
            since = nowSec;
        } else if (since == 0) {
            since = nowSec;
        }
        return new String[] { state, String.valueOf(since) };
    }

    /** Record the pair that an outgoing request is about to carry. */
    synchronized void markSent(String[] pair) {
        if (pair != null && pair.length == 2) sentState = pair[0];
    }

    /** True when the sampled state has not gone out in a heartbeat yet. */
    synchronized boolean unsent(String[] pair) {
        return pair == null || pair.length != 2 || !pair[0].equals(sentState);
    }
}
