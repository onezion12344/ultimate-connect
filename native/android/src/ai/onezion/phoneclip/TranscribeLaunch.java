package ai.onezion.phoneclip;

import android.content.Intent;

import java.security.SecureRandom;

/**
 * Same-process launch marker for the in-app picker path.
 *
 * The exported activity must show a confirmation for anything an external app
 * sends. MainActivity's own picker result is already a user choice, so it adds
 * this process-local token to skip the sheet. A token is unguessable from
 * outside the process because it is generated at class load and never stored;
 * if the process restarts, the launch fails closed to the confirmation sheet.
 */
final class TranscribeLaunch {
    static final String EXTRA_TRUST = "ai.onezion.phoneclip.trustedLaunch";
    private static final String TOKEN = newToken();

    private TranscribeLaunch() {}

    static String token() {
        return TOKEN;
    }

    static boolean isTrusted(Intent intent) {
        return intent != null && TOKEN.equals(intent.getStringExtra(EXTRA_TRUST));
    }

    private static String newToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder b = new StringBuilder(32);
        for (byte value : bytes) b.append(String.format("%02x", value));
        return b.toString();
    }
}
