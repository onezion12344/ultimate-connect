package ai.onezion.phoneclip;

/**
 * Consent rules for the screen-time content path. Kept pure so the host tests
 * can prove that stale legacy flags cannot arm capture.
 *
 * The signature deliberately does not take stContent/stFrames: those keys are
 * ignored. Only a shipped build plus a versioned explicit screenshot consent
 * can arm capture; OCR is a second, independent opt-in.
 */
final class ScreenTimeConsent {
    static final int SHOT_VERSION = 1;

    private ScreenTimeConsent() {}

    static boolean contentArmed(boolean shipped, int shotConsent, int required) {
        return shipped && shotConsent >= required;
    }

    static boolean ocrArmed(boolean contentArmed, boolean ocrOptIn) {
        return contentArmed && ocrOptIn;
    }

    static boolean secureTextArmed(boolean contentArmed, boolean secureTextOptIn) {
        return contentArmed && secureTextOptIn;
    }
}
