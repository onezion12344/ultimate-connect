package ai.onezion.phoneclip;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * The MCP / API bearer token: 32 SecureRandom bytes, hex encoded, compared in
 * constant time. Pure Java so rotation and the compare rule are host-tested.
 *
 * This token is separate from the inference token and is required from every
 * peer, loopback included: another app on the phone must not read the owner's
 * files just because it shares the device.
 */
final class ApiToken {
    static final int BYTES = 32;
    static final int HEX_LEN = BYTES * 2;
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    interface Store {
        String read();

        /** Must return the result of a synchronous commit. */
        boolean write(String value);
    }

    static String generate() {
        byte[] bytes = new byte[BYTES];
        RANDOM.nextBytes(bytes);
        char[] out = new char[HEX_LEN];
        for (int i = 0; i < BYTES; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0f];
        }
        return new String(out);
    }

    static boolean valid(String token) {
        if (token == null || token.length() != HEX_LEN) return false;
        for (int i = 0; i < HEX_LEN; i++) {
            char c = token.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    /** Constant-time compare; a null or empty expected token never matches. */
    static boolean matches(String presented, String expected) {
        if (presented == null || expected == null || expected.isEmpty()) return false;
        return MessageDigest.isEqual(presented.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8));
    }

    /** Return the stored token, or generate one; null means the commit failed. */
    static String ensure(Store store, String avoid) {
        String current = store.read();
        if (valid(current) && !current.equals(avoid)) return current;
        for (int i = 0; i < 4; i++) {
            String next = generate();
            if (next.equals(avoid)) continue;
            if (store.write(next)) return next;
        }
        return null;
    }

    /** Replace the token at once; false means no commit succeeded, so keep the old one. */
    static boolean rotate(Store store, String avoid) {
        for (int i = 0; i < 4; i++) {
            String next = generate();
            if (next.equals(avoid)) continue;
            if (store.write(next)) return true;
        }
        return false;
    }

    private ApiToken() {}
}
