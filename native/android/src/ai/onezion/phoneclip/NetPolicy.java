package ai.onezion.phoneclip;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Peer classification and constant-time token comparison. Pure Java. */
final class NetPolicy {
    enum Source { LOOPBACK, PRIVATE, PUBLIC }

    static Source classify(String host) {
        if (host == null) return Source.PUBLIC;
        String h = host.trim();
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.equals("::1") || h.equals("0:0:0:0:0:0:0:1")) return Source.LOOPBACK;
        if (h.regionMatches(true, 0, "::ffff:", 0, 7)) h = h.substring(7);
        byte[] ip = parseIpv4(h);
        if (ip == null) return Source.PUBLIC;
        int a = ip[0] & 0xff;
        int b = ip[1] & 0xff;
        if (a == 127) return Source.LOOPBACK;
        if (a == 10) return Source.PRIVATE;
        if (a == 172 && b >= 16 && b <= 31) return Source.PRIVATE;
        if (a == 192 && b == 168) return Source.PRIVATE;
        if (a == 100 && b >= 64 && b <= 127) return Source.PRIVATE;
        return Source.PUBLIC;
    }

    static boolean allows(Source source, String presented, String expected) {
        if (source == Source.PUBLIC) return false;
        if (source == Source.LOOPBACK) return true;
        return constantTimeEquals(presented, expected);
    }

    static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        byte[] x = a.getBytes(StandardCharsets.UTF_8);
        byte[] y = b.getBytes(StandardCharsets.UTF_8);
        int diff = x.length ^ y.length;
        int n = Math.min(x.length, y.length);
        for (int i = 0; i < n; i++) diff |= x[i] ^ y[i];
        return diff == 0;
    }

    /** Header map keys must be lowercased by the caller. */
    static String bearer(Map<String, String> headers) {
        String h = headers.get("authorization");
        if (h != null && h.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return h.substring(7).trim();
        }
        String t = headers.get("x-phoneclip-token");
        return t == null ? null : t.trim();
    }

    private static byte[] parseIpv4(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) return null;
            int v = 0;
            for (int j = 0; j < parts[i].length(); j++) {
                char c = parts[i].charAt(j);
                if (c < '0' || c > '9') return null;
                v = v * 10 + (c - '0');
            }
            if (v > 255) return null;
            out[i] = (byte) v;
        }
        return out;
    }

    private NetPolicy() {}
}
