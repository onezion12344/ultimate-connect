package ai.onezion.phoneclip;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * The only commands the Mac may ask the phone to run. This is an allowlist,
 * not a filter: anything not matched here is refused before it reaches the
 * shell-identity process.
 *
 * The list covers reads (properties, settings, dumpsys), capture (screencap)
 * and UI driving for background app control: input keyevent/tap/swipe steer
 * whatever is on screen and am start -n brings one of a package's own
 * activities to the front. Two rules keep this from growing into a remote
 * shell:
 *  - every command is matched token by token; no pattern allows free text;
 *  - arguments that name a target (properties, settings keys, output paths,
 *    components, coordinates, durations) are constrained by shape, not by
 *    "does it look dangerous".
 *
 * Free-text entry (input text) and process control (am force-stop, am
 * broadcast, am instrument) stay out of scope on purpose: no free text, and
 * the blast radius stays small.
 */
final class ExecPolicy {

    private static final Set<String> DUMPSYS = new HashSet<>(Arrays.asList(
            "battery", "power", "audio", "display", "wifi", "bluetooth_manager",
            "media_session", "meminfo", "cpuinfo", "diskstats", "usagestats",
            "package", "thermalservice"));

    private static final Set<String> SETTINGS_NS = new HashSet<>(Arrays.asList(
            "system", "secure", "global"));

    /** Package part of an am start -n component, e.g. com.tencent.mm. */
    private static final String PKG_RE = "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+";

    /** Class part: ".Relative" or "pkg.FullyQualified"; no slashes, no spaces. */
    private static final String CLS_RE = "(\\.)?[A-Za-z0-9_$.]+";

    /**
     * A class that the CLS_RE shape alone would still let ".." through, so
     * after stripping the one relative leading dot the rest must be a clean
     * identifier chain: no "..", no trailing dot, every segment letter-led.
     */
    private static boolean classShape(String cls) {
        if (!cls.matches(CLS_RE)) return false;
        String body = cls.startsWith(".") ? cls.substring(1) : cls;
        return !body.isEmpty() && !body.contains("..") && !body.endsWith(".")
                && body.matches("[A-Za-z_][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");
    }

    /** @return null when allowed, otherwise a short reason for the Mac. */
    static String check(String[] argv) {
        if (argv == null || argv.length == 0 || argv.length > 32) return "bad argv";
        for (String a : argv) {
            if (a == null || a.isEmpty() || a.length() > 512) return "bad arg";
            if (a.indexOf('\0') >= 0) return "bad arg";
        }
        switch (argv[0]) {
            case "id":
                return argv.length == 1 ? null : "id takes no arguments";
            case "getprop":
                if (argv.length == 1) return null;
                return argv.length == 2 && key(argv[1]) ? null : "bad property";
            case "pm":
                return checkPm(argv);
            case "settings":
                return checkSettings(argv);
            case "input":
                return checkInput(argv);
            case "dumpsys":
                return argv.length == 2 && DUMPSYS.contains(argv[1]) ? null : "dumpsys not allowed";
            case "screencap":
                return checkScreencap(argv);
            case "am":
                return checkAm(argv);
            default:
                return "not allowed: " + argv[0];
        }
    }

    /** pm list packages [-3|-s|-e|-d|-f] [--user 0] */
    private static String checkPm(String[] argv) {
        if (argv.length < 3 || !"list".equals(argv[1]) || !"packages".equals(argv[2])) {
            return "only pm list packages";
        }
        boolean userSeen = false;
        for (int i = 3; i < argv.length; i++) {
            String a = argv[i];
            if ("-3".equals(a) || "-s".equals(a) || "-e".equals(a)
                    || "-d".equals(a) || "-f".equals(a)) continue;
            if ("--user".equals(a) && !userSeen && i + 1 < argv.length
                    && "0".equals(argv[i + 1])) {
                userSeen = true;
                i++;
                continue;
            }
            return "pm filter not allowed";
        }
        return null;
    }

    /** settings get <system|secure|global> <key> */
    private static String checkSettings(String[] argv) {
        if (argv.length != 4 || !"get".equals(argv[1])) return "only settings get";
        if (!SETTINGS_NS.contains(argv[2])) return "settings namespace not allowed";
        return key(argv[3]) ? null : "bad settings key";
    }

    /**
     * input keyevent <code|KEYCODE_NAME>, input tap <x> <y>,
     * input swipe <x1> <y1> <x2> <y2> [durationMs].
     */
    private static String checkInput(String[] argv) {
        if (argv.length < 3) return "input needs arguments";
        String sub = argv[1];
        if ("keyevent".equals(sub)) {
            if (argv.length != 3) return "only input keyevent <code>";
            String code = argv[2];
            if (code.matches("[0-9]{1,4}")) {
                int n = Integer.parseInt(code);
                return n >= 0 && n <= 300 ? null : "keycode out of range";
            }
            return code.matches("KEYCODE_[A-Z0-9_]{1,48}") ? null : "bad keycode";
        }
        if ("tap".equals(sub)) {
            if (argv.length != 4) return "input tap takes x y";
            return coord(argv[2]) && coord(argv[3]) ? null : "bad tap coordinates";
        }
        if ("swipe".equals(sub)) {
            if (argv.length != 6 && argv.length != 7) {
                return "input swipe takes x1 y1 x2 y2 [durationMs]";
            }
            for (int i = 2; i <= 5; i++) {
                if (!coord(argv[i])) return "bad swipe coordinates";
            }
            if (argv.length == 7 && !duration(argv[6])) return "bad swipe duration";
            return null;
        }
        return "only input keyevent, tap or swipe";
    }

    /** Screen coordinate: an integer 0..9999. */
    private static boolean coord(String s) {
        return s.matches("[0-9]{1,4}");
    }

    /** Swipe duration: an integer 1..10000 ms. */
    private static boolean duration(String s) {
        if (!s.matches("[0-9]{1,5}")) return false;
        int n = Integer.parseInt(s);
        return n >= 1 && n <= 10000;
    }

    /**
     * am start -n <pkg>[/.]<class> — the only am form. The class must belong
     * to the package itself (relative ".Cls" or fully-qualified "pkg.Cls"),
     * so the Mac can only bring that one package's activities forward.
     * Extras, actions, force-stop, broadcast and instrument are all refused.
     */
    private static String checkAm(String[] argv) {
        if (argv.length != 4 || !"start".equals(argv[1]) || !"-n".equals(argv[2])) {
            return "only am start -n";
        }
        String comp = argv[3];
        int slash = comp.indexOf('/');
        if (slash <= 0) return "bad component";
        String pkg = comp.substring(0, slash);
        String cls = comp.substring(slash + 1);
        if (!pkg.matches(PKG_RE) || !classShape(cls)) return "bad component";
        if (!cls.startsWith(".") && !cls.startsWith(pkg + ".")) {
            return "class not in package";
        }
        return null;
    }

    /** screencap -p <path under /storage/emulated/0>, PNG only. */
    private static String checkScreencap(String[] argv) {
        if (argv.length != 3 || !"-p".equals(argv[1])) return "only screencap -p";
        String path = argv[2];
        if (!path.startsWith("/storage/emulated/0/")) return "path outside shared storage";
        if (path.contains("..") || path.contains("//")) return "bad path";
        if (!path.toLowerCase(java.util.Locale.ROOT).endsWith(".png")) return "png only";
        return null;
    }

    private static boolean key(String s) {
        return s.matches("[A-Za-z0-9._-]{1,128}");
    }

    private ExecPolicy() {}
}
