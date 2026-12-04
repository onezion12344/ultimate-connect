#!/bin/bash
# Host tests for the Stage 1 ShortCuts ingress core slice.
# Compiles ShortcutReceipt and ShortcutIngressSource from source into a private
# temp dir and exercises every branch. Pure JVM: no android.jar, no device, no
# network, no app wiring. The slice is recompiled on every run so the test
# always checks the current source, not a stale build.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
JAVAC="${JAVAC:-javac}"
JAVA="${JAVA:-java}"
SRC1="$ROOT/src/ai/onezion/phoneclip/ShortcutReceipt.java"
SRC2="$ROOT/src/ai/onezion/phoneclip/ShortcutIngressSource.java"

command -v "$JAVAC" >/dev/null 2>&1 || { echo "javac not found"; exit 1; }
command -v "$JAVA" >/dev/null 2>&1 || { echo "java not found"; exit 1; }

T="$(mktemp -d "${TMPDIR:-/tmp}/shortcut-ingress.XXXXXX")"
trap 'rm -rf "$T"' EXIT HUP INT TERM

pass=0
fail=0

check() {
    local name="$1" ok="$2" detail="${3:-}"
    if [ "$ok" = "1" ]; then
        echo "PASS  $name"
        pass=$((pass + 1))
    else
        echo "FAIL  $name${detail:+  ($detail)}"
        fail=$((fail + 1))
    fi
}

cat > "$T/Harness.java" <<'JAVA'
import ai.onezion.phoneclip.ShortcutIngressSource;
import ai.onezion.phoneclip.ShortcutReceipt;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Locale;

public final class Harness {
    private static int pass;
    private static int fail;

    private interface Action {
        void run();
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("PASS  " + name);
        } else {
            fail++;
            System.out.println("FAIL  " + name + (detail == null ? "" : "  (" + detail + ")"));
        }
    }

    private static void eq(String name, String expected, String actual) {
        check(name, expected.equals(actual), "expected=" + expected + " got=" + actual);
    }

    private static void rejects(String name, Action action) {
        try {
            action.run();
            check(name, false, "no exception");
        } catch (IllegalArgumentException expected) {
            check(name, true, null);
        } catch (RuntimeException other) {
            check(name, false, "wrong exception " + other.getClass().getName());
        }
    }

    private static String overlong() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i <= ShortcutReceipt.MAX_EVENT_ID_LENGTH; i++) {
            b.append('a');
        }
        return b.toString();
    }

    public static void main(String[] args) {
        final String eventId = "evt-0001";
        final long fakeNow = 1764712800000L;
        final int count = 3;

        // 1. Default off: a disabled source returns no receipt at all.
        check("1.disabled returns null",
                ShortcutIngressSource.appButtonReceipt(false, eventId, fakeNow, count) == null,
                null);
        check("1.disabled ignores unsafe id",
                ShortcutIngressSource.appButtonReceipt(false, "a\"b", fakeNow, count) == null,
                null);
        String enabledReceipt =
                ShortcutIngressSource.appButtonReceipt(true, eventId, fakeNow, count);
        ShortcutIngressSource.appButtonReceipt(false, eventId, fakeNow, count);
        eq("1.disable preserves prior receipt value", enabledReceipt,
                ShortcutIngressSource.appButtonReceipt(true, eventId, fakeNow, count));

        // 2. Enabled: one exact, bounded, metadata-only receipt.
        String expected = "{\"schema\":\"onezion.shortcut.receipt/v1\","
                + "\"event_id\":\"evt-0001\","
                + "\"source\":{\"kind\":\"app_button\"},"
                + "\"action\":\"local.receipt\","
                + "\"status\":\"recorded\","
                + "\"content_included\":false,"
                + "\"at\":1764712800000,"
                + "\"count\":3}";
        eq("2.exact receipt string", expected, enabledReceipt);
        check("2.explicit action local.receipt",
                enabledReceipt != null
                        && enabledReceipt.contains("\"action\":\"local.receipt\""),
                null);
        check("2.status recorded",
                enabledReceipt != null
                        && enabledReceipt.contains("\"status\":\"recorded\""),
                null);
        check("2.content_included false",
                enabledReceipt != null
                        && enabledReceipt.contains("\"content_included\":false"),
                null);
        check("2.source kind app_button",
                enabledReceipt != null
                        && enabledReceipt.contains("\"source\":{\"kind\":\"app_button\"}"),
                null);
        check("2.at is supplied clock",
                enabledReceipt != null && enabledReceipt.contains("\"at\":1764712800000"),
                null);
        check("2.count is supplied count",
                enabledReceipt != null && enabledReceipt.contains("\"count\":3"),
                null);
        check("2.zero bounds accepted",
                ShortcutIngressSource.appButtonReceipt(true, eventId, 0L, 0) != null,
                null);
        rejects("2.negative at rejected",
                () -> ShortcutIngressSource.appButtonReceipt(true, eventId, -1L, count));
        rejects("2.negative count rejected",
                () -> ShortcutIngressSource.appButtonReceipt(true, eventId, fakeNow, -1));
        rejects("2.empty event id rejected",
                () -> ShortcutIngressSource.appButtonReceipt(true, "", fakeNow, count));
        rejects("2.null event id rejected",
                () -> ShortcutIngressSource.appButtonReceipt(true, null, fakeNow, count));
        rejects("2.overlong event id rejected",
                () -> ShortcutIngressSource.appButtonReceipt(true, overlong(), fakeNow, count));

        // 3. Source allowlist: only app_button is accepted in this stage.
        rejects("3.qs_tile rejected",
                () -> ShortcutReceipt.forSource("qs_tile", eventId, fakeNow, count));
        rejects("3.empty source rejected",
                () -> ShortcutReceipt.forSource("", eventId, fakeNow, count));
        rejects("3.null source rejected",
                () -> ShortcutReceipt.forSource(null, eventId, fakeNow, count));
        rejects("3.case-variant source rejected",
                () -> ShortcutReceipt.forSource("APP_BUTTON", eventId, fakeNow, count));

        boolean destructive = false;
        for (Method m : ShortcutIngressSource.class.getDeclaredMethods()) {
            String n = m.getName().toLowerCase(Locale.ROOT);
            if (n.contains("clear") || n.contains("reset")
                    || n.contains("delete") || n.contains("remove")) {
                destructive = true;
            }
        }
        for (Method m : ShortcutReceipt.class.getDeclaredMethods()) {
            String n = m.getName().toLowerCase(Locale.ROOT);
            if (n.contains("clear") || n.contains("reset")
                    || n.contains("delete") || n.contains("remove")) {
                destructive = true;
            }
        }
        check("3.no destructive clear API", !destructive, null);

        boolean mutableState = false;
        for (Class<?> c : new Class<?>[] {ShortcutReceipt.class, ShortcutIngressSource.class}) {
            for (Field f : c.getDeclaredFields()) {
                int mod = f.getModifiers();
                if (Modifier.isStatic(mod) && !Modifier.isFinal(mod)) {
                    mutableState = true;
                }
            }
        }
        check("3.no mutable static state", !mutableState, null);

        // 4. A quote or backslash in the event id can never break the string.
        rejects("4.quote event id rejected",
                () -> ShortcutIngressSource.appButtonReceipt(true, "evt\"break", fakeNow, count));
        rejects("4.backslash event id rejected",
                () -> ShortcutIngressSource.appButtonReceipt(true, "evt\\break", fakeNow, count));
        rejects("4.newline event id rejected",
                () -> ShortcutIngressSource.appButtonReceipt(true, "evt\nbreak", fakeNow, count));
        rejects("4.control event id rejected",
                () -> ShortcutIngressSource.appButtonReceipt(true, "evt\u0000break", fakeNow, count));
        rejects("4.space event id rejected",
                () -> ShortcutIngressSource.appButtonReceipt(true, "evt break", fakeNow, count));
        check("4.safe separator event id accepted",
                ShortcutIngressSource.appButtonReceipt(true, "a-b_c.d:e", fakeNow, count) != null,
                null);

        // 5. The receipt carries no content-bearing field.
        String receipt = ShortcutIngressSource.appButtonReceipt(true, eventId, fakeNow, count);
        String lower = receipt == null ? "" : receipt.toLowerCase(Locale.ROOT);
        String[] banned = {
            "\"text\"", "text_sha256", "\"file\"", "\"url\"", "token", "clipboard",
            "\"path\"", "\"device\"", "\"route\"", "\"name\"", "sha256"
        };
        for (String b : banned) {
            check("5.receipt has no " + b, !lower.contains(b), null);
        }

        System.out.println("RESULT: " + pass + " passed, " + fail + " failed");
        if (fail > 0) {
            System.exit(1);
        }
    }
}
JAVA

mkdir -p "$T/classes"
"$JAVAC" --release 17 -d "$T/classes" "$SRC1" "$SRC2" "$T/Harness.java"

set +e
"$JAVA" -cp "$T/classes" Harness > "$T/harness.out" 2>&1
java_rc=$?
set -e
cat "$T/harness.out"

h_pass=$(grep -c '^PASS  ' "$T/harness.out" 2>/dev/null || true)
h_fail=$(grep -c '^FAIL  ' "$T/harness.out" 2>/dev/null || true)
pass=$((pass + h_pass))
fail=$((fail + h_fail))
if [ "$java_rc" -eq 0 ]; then
    check "harness exit status is zero" 1
else
    check "harness exit status is zero" 0 "exit $java_rc"
fi

# 6. Source scan: the two new files stay free of platform and payload surfaces.
SCAN_PATTERNS=(
    'import[[:space:]]+android'
    'android\.'
    'ClipboardManager'
    'getPrimaryClip'
    'SendClipActivity'
    'java\.net'
    'HttpURLConnection'
    'Tasker'
    'token'
    'clipboard'
)
for f in "$SRC1" "$SRC2"; do
    for p in "${SCAN_PATTERNS[@]}"; do
        if grep -E -i -n "$p" "$f" >/dev/null 2>&1; then
            check "6.$(basename "$f") free of /$p/" 0
        else
            check "6.$(basename "$f") free of /$p/" 1
        fi
    done
done

# The whole run must stay within the 10 MiB host budget.
kb=$(du -sk "$T" | awk '{print $1}')
if [ "$kb" -le 10240 ]; then
    check "7.temp dir under 10 MiB" 1
else
    check "7.temp dir under 10 MiB" 0 "${kb} KiB"
fi

echo "RESULT: $pass passed, $fail failed"
if [ "$fail" -ne 0 ]; then
    exit 1
fi
