#!/bin/bash
# JVM tests for the exec allowlist. ExecPolicy is the security boundary between
# the Mac and the phone's shell identity, so every branch gets a case, positive
# and negative. ExecPolicy.java is recompiled from source on every run so the
# test always exercises the current boundary, not the last Gradle build.
# Runs on the host, no device and no Shizuku needed.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
JAR=$(ls /opt/homebrew/share/android-commandlinetools/platforms/android-*/android.jar 2>/dev/null | tail -1)
[ -n "$JAR" ] || { echo "android.jar not found"; exit 1; }

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
mkdir -p "$T/ai/onezion/phoneclip"
javac --release 17 -cp "$JAR" -d "$T" \
  "$ROOT/src/ai/onezion/phoneclip/ExecPolicy.java"
cat > "$T/ai/onezion/phoneclip/ExecPolicyTest.java" <<'JAVA'
package ai.onezion.phoneclip;

public class ExecPolicyTest {
    static int pass, fail;

    static void allow(String name, String... argv) {
        String r = ExecPolicy.check(argv);
        report(r == null, name, r);
    }

    static void deny(String name, String... argv) {
        String r = ExecPolicy.check(argv);
        report(r != null, name, r);
    }

    static void report(boolean ok, String name, String r) {
        (ok ? System.out : System.err)
                .println((ok ? "PASS  " : "FAIL  ") + name + (ok ? "" : "  (got: " + r + ")"));
        if (ok) pass++; else fail++;
    }

    public static void main(String[] a) {
        allow("id", "id");
        deny("id with args", "id", "-u");

        allow("getprop all", "getprop");
        allow("getprop ro.build.version.sdk", "getprop", "ro.build.version.sdk");
        allow("getprop persist.vendor.foo-1", "getprop", "persist.vendor.foo-1");
        deny("getprop injection", "getprop", "ro.foo;id");
        deny("getprop two keys", "getprop", "a", "b");
        deny("getprop space", "getprop", "ro foo");

        allow("pm list packages", "pm", "list", "packages");
        allow("pm list packages -3", "pm", "list", "packages", "-3");
        allow("pm list packages -f --user 0", "pm", "list", "packages", "-f", "--user", "0");
        deny("pm install", "pm", "install", "/sdcard/x.apk");
        deny("pm uninstall", "pm", "uninstall", "x");
        deny("pm list packages --user 1", "pm", "list", "packages", "--user", "1");
        deny("pm list permissions", "pm", "list", "permissions");

        allow("settings get secure android_id", "settings", "get", "secure", "android_id");
        allow("settings get global adb_enabled", "settings", "get", "global", "adb_enabled");
        deny("settings put", "settings", "put", "secure", "x", "1");
        deny("settings get wrong ns", "settings", "get", "ssaid", "android_id");
        deny("settings get bad key", "settings", "get", "secure", "a b");

        allow("input keyevent 26", "input", "keyevent", "26");
        allow("input keyevent KEYCODE_HOME", "input", "keyevent", "KEYCODE_HOME");
        deny("input keyevent 9999", "input", "keyevent", "9999");
        deny("input keyevent shell", "input", "keyevent", "26;id");
        deny("input text hi", "input", "text", "hi");
        deny("input alone", "input");
        deny("input keyevent extra", "input", "keyevent", "26", "extra");

        allow("input tap 100 200", "input", "tap", "100", "200");
        allow("input tap 0 0", "input", "tap", "0", "0");
        deny("input tap negative", "input", "tap", "-1", "200");
        deny("input tap one coord", "input", "tap", "100");
        deny("input tap out of range", "input", "tap", "10000", "200");
        deny("input tap extra", "input", "tap", "1", "2", "3");

        allow("input swipe", "input", "swipe", "10", "20", "30", "40");
        allow("input swipe duration", "input", "swipe", "10", "20", "30", "40", "500");
        allow("input swipe duration max", "input", "swipe", "10", "20", "30", "40", "10000");
        deny("input swipe duration 0", "input", "swipe", "10", "20", "30", "40", "0");
        deny("input swipe duration over", "input", "swipe", "10", "20", "30", "40", "10001");
        deny("input swipe three coords", "input", "swipe", "10", "20", "30");
        deny("input swipe bad coord", "input", "swipe", "10", "20", "-5", "40");
        deny("input monkey", "input", "monkey");

        allow("am start relative", "am", "start", "-n", "com.tencent.mm/.ui.LauncherUI");
        allow("am start fully qualified",
                "am", "start", "-n", "com.tencent.mm/com.tencent.mm.ui.LauncherUI");
        deny("am start no slash", "am", "start", "-n", "com.tencent.mm");
        deny("am start action", "am", "start", "-a", "android.intent.action.VIEW");
        deny("am start with extras",
                "am", "start", "-n", "com.tencent.mm/.ui.LauncherUI", "--es", "k", "v");
        deny("am start class in other package",
                "am", "start", "-n", "com.tencent.mm/other.pkg.Cls");
        deny("am start space in component", "am", "start", "-n", "com.tencent.mm/.ui LauncherUI");
        deny("am start traversal", "am", "start", "-n", "com.tencent.mm/../evil");
        deny("am force-stop", "am", "force-stop", "com.tencent.mm");
        deny("am broadcast", "am", "broadcast", "-a", "x");
        deny("am alone", "am");

        allow("dumpsys battery", "dumpsys", "battery");
        allow("dumpsys package", "dumpsys", "package");
        deny("dumpsys window", "dumpsys", "window");
        deny("dumpsys with args", "dumpsys", "battery", "all");

        allow("screencap png", "screencap", "-p", "/storage/emulated/0/Download/s.png");
        allow("screencap PNG upper", "screencap", "-p", "/storage/emulated/0/s.PNG");
        deny("screencap outside shared", "screencap", "-p", "/data/local/tmp/s.png");
        deny("screencap traversal", "screencap", "-p", "/storage/emulated/0/../data/x.png");
        deny("screencap jpg", "screencap", "-p", "/storage/emulated/0/s.jpg");
        deny("screencap no -p", "screencap", "/storage/emulated/0/s.png");

        deny("sh", "sh", "-c", "id");
        deny("empty argv");
        deny("empty arg", "id", "");
        deny("too many args", "getprop", "a", "b", "c", "d", "e", "f", "g", "h",
                "i", "j", "k", "l", "m", "n", "o", "p", "q", "r", "s", "t",
                "u", "v", "w", "x", "y", "z", "aa", "bb", "cc", "dd", "ee", "ff", "gg");

        System.out.println("RESULT: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
JAVA

javac --release 17 -cp "$JAR:$T" -d "$T" \
  "$T/ai/onezion/phoneclip/ExecPolicyTest.java"
java -cp "$JAR:$T" ai.onezion.phoneclip.ExecPolicyTest
