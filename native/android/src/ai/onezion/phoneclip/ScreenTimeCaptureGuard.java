package ai.onezion.phoneclip;

/**
 * Binds one capture request to the window state observed when it started.
 * A whole-display screenshot is not proof of window ownership, so a callback
 * is accepted only if nothing invalidated the request and the same package is
 * still foreground while the screen is on and unlocked.
 *
 * Pure Java: the host tests exercise stale prefs, changed/locked windows,
 * missing scope and pending callbacks.
 */
final class ScreenTimeCaptureGuard {
    private long generation;
    private String pkg = "";
    private boolean pending;

    /** Arm a request; an empty package scope is rejected (returns 0). */
    synchronized long begin(String pkg) {
        if (pkg == null || pkg.isEmpty()) return 0;
        generation++;
        this.pkg = pkg;
        pending = true;
        return generation;
    }

    /** Window change, screen off/lock, pause, revoke or clear. */
    synchronized void invalidate() {
        generation++;
        pending = false;
        pkg = "";
    }

    synchronized boolean valid(long requestGeneration, String currentPkg,
                               boolean screenOn, boolean unlocked) {
        return pending && requestGeneration != 0 && requestGeneration == generation
                && pkg.equals(currentPkg) && screenOn && unlocked;
    }

    synchronized void done(long requestGeneration) {
        if (requestGeneration == generation) pending = false;
    }
}
