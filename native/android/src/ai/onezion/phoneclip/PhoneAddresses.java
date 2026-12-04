package ai.onezion.phoneclip;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The addresses the API would actually serve: Tailscale 100.64/10 first, then
 * RFC1918, deduped and sorted. Public, loopback and IPv6 addresses are dropped,
 * so the UI never prints an endpoint a computer cannot reach and the heartbeat
 * never advertises one.
 */
final class PhoneAddresses {
    static List<String> filter(List<String> addresses) {
        List<String> tailscale = new ArrayList<>();
        List<String> lan = new ArrayList<>();
        if (addresses != null) {
            for (String raw : addresses) {
                String h = raw == null ? "" : raw.trim();
                int pct = h.indexOf('%');
                if (pct > 0) h = h.substring(0, pct);
                if (NetPolicy.classify(h) != NetPolicy.Source.PRIVATE) continue;
                if (isTailscale(h)) {
                    if (!tailscale.contains(h)) tailscale.add(h);
                } else if (!lan.contains(h)) {
                    lan.add(h);
                }
            }
        }
        Collections.sort(lan);
        tailscale.addAll(lan);
        return tailscale;
    }

    static String best(List<String> addresses) {
        List<String> filtered = filter(addresses);
        return filtered.isEmpty() ? "127.0.0.1" : filtered.get(0);
    }

    static boolean isTailscale(String ip) {
        String[] parts = ip == null ? new String[0] : ip.split("\\.");
        if (parts.length != 4) return false;
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            return a == 100 && b >= 64 && b <= 127;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private PhoneAddresses() {}
}
