#!/bin/bash
# Host tests for the screen-time plugin's pure timeline logic.
# No device, no Android framework: javac + java only.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
mkdir -p "$T/ai/onezion/phoneclip"

cat > "$T/ai/onezion/phoneclip/ScreenTimeTest.java" <<'JAVA'
package ai.onezion.phoneclip;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ScreenTimeTest {
    static int pass, fail;

    static void check(String name, boolean ok) {
        (ok ? System.out : System.err).println((ok ? "PASS  " : "FAIL  ") + name);
        if (ok) pass++; else fail++;
    }

    static long at(long dayStart, int hour, int minute) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(dayStart);
        c.set(Calendar.HOUR_OF_DAY, hour);
        c.set(Calendar.MINUTE, minute);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    static ScreenTimeLogic.Ev ev(long ts, String kind, String pkg, String title) {
        return new ScreenTimeLogic.Ev(ts, kind, pkg, title, "");
    }

    static ScreenTimeLogic.Ev txt(long ts, String pkg, String title, String text) {
        return new ScreenTimeLogic.Ev(ts, "text", pkg, title, text);
    }

    static Map<String, String> labels(String pkg, String label) {
        Map<String, String> m = new HashMap<>();
        m.put(pkg, label);
        return m;
    }

    static ScreenTimeLogic.Day build(List<ScreenTimeLogic.Ev> events,
                                     ScreenTimeLogic.Usage usage,
                                     long d0, long d1) {
        return ScreenTimeLogic.build(events, usage, d0, d1, null);
    }

    public static void main(String[] args) {
        long d0 = ScreenTimeLogic.startOf("2026-12-02");
        long d1 = ScreenTimeLogic.nextDayStart(d0);
        String CHROME = "com.android.chrome";
        String WECHAT = "com.tencent.mm";
        String SYSTEM = "com.android.systemui";

        check("day key round-trips", "2026-12-02".equals(ScreenTimeLogic.dayKey(d0)));

        // 1. One foreground session, closed by an explicit background event.
        List<ScreenTimeLogic.Ev> e = new ArrayList<>();
        e.add(ev(at(d0, 9, 0), "app_fg", CHROME, "News - Chrome"));
        e.add(ev(at(d0, 9, 10), "app_bg", CHROME, ""));
        ScreenTimeLogic.Day d = build(e, null, d0, d1);
        check("one segment", d.segments.size() == 1);
        check("ten minutes", d.segments.get(0).ms() == 10 * 60_000L);
        check("app label", "Chrome".equals(d.segments.get(0).app));
        check("browsing category", "browsing".equals(d.segments.get(0).category));

        // 2. App switch closes the old segment at the switch timestamp.
        e = new ArrayList<>();
        e.add(ev(at(d0, 9, 0), "app_fg", CHROME, "GitHub"));
        e.add(ev(at(d0, 9, 5), "window", WECHAT, "微信"));
        e.add(ev(at(d0, 9, 8), "app_bg", WECHAT, ""));
        d = build(e, null, d0, d1);
        check("switch makes two segments", d.segments.size() == 2);
        check("first is five minutes", d.segments.get(0).ms() == 5 * 60_000L);
        check("wechat is communication",
                "communication".equals(d.segments.get(1).category));

        // 3. Screen off closes even after a long quiet stretch.
        e = new ArrayList<>();
        e.add(ev(at(d0, 10, 0), "app_fg", CHROME, "Video"));
        e.add(ev(at(d0, 10, 20), "screen_off", "", ""));
        d = build(e, null, d0, d1);
        check("screen off keeps the full 20m", d.segments.size() == 1
                && d.segments.get(0).ms() == 20 * 60_000L);

        // 4. A new app after an idle gap stops crediting the forgotten one.
        e = new ArrayList<>();
        e.add(ev(at(d0, 11, 0), "app_fg", CHROME, "Old"));
        e.add(ev(at(d0, 12, 0), "app_fg", WECHAT, "微信"));
        e.add(ev(at(d0, 12, 3), "app_bg", WECHAT, ""));
        d = build(e, null, d0, d1);
        check("idle gap closes at five minutes", d.segments.size() == 2
                && d.segments.get(0).ms() == 5 * 60_000L);
        check("new app gets its own segment",
                WECHAT.equals(d.segments.get(1).pkg)
                && d.segments.get(1).ms() == 3 * 60_000L);

        // 5. Adjacent same-app sessions merge into one card.
        e = new ArrayList<>();
        e.add(ev(at(d0, 12, 0), "app_fg", CHROME, "Docs"));
        e.add(ev(at(d0, 12, 5), "app_bg", CHROME, ""));
        e.add(ev(at(d0, 12, 6), "app_fg", CHROME, "Docs"));
        e.add(ev(at(d0, 12, 10), "app_bg", CHROME, ""));
        d = build(e, null, d0, d1);
        check("same app within 2m merges", d.segments.size() == 1);
        check("merged span is ten minutes",
                d.segments.get(0).ms() == 10 * 60_000L);

        // 6. A short different-app flicker is dropped; chrome bridges the gap.
        e = new ArrayList<>();
        e.add(ev(at(d0, 13, 0), "app_fg", CHROME, "Docs"));
        e.add(ev(at(d0, 13, 4), "window", SYSTEM, "System UI"));
        e.add(ev(at(d0, 13, 4) + 3_000, "window", CHROME, "Docs"));
        e.add(ev(at(d0, 13, 8), "app_bg", CHROME, ""));
        d = build(e, null, d0, d1);
        check("flicker dropped, chrome merged", d.segments.size() == 1);
        check("chrome covers the flicker", d.segments.get(0).ms() == 8 * 60_000L);

        // 7. Title similarity.
        check("similar titles merge",
                ScreenTimeLogic.similarTitle("Inbox - Gmail", "Inbox - Gmail - Chrome"));
        check("unrelated titles do not merge",
                !ScreenTimeLogic.similarTitle("GitHub", "YouTube"));
        check("empty title matches anything",
                ScreenTimeLogic.similarTitle("", "Anything"));

        // 8. Categories.
        check("wechat is communication",
                "communication".equals(ScreenTimeLogic.categoryFor(WECHAT, "")));
        check("youtube app is video",
                "video".equals(ScreenTimeLogic.categoryFor(
                        "com.google.android.youtube", "")));
        check("chrome + youtube title is video",
                "video".equals(ScreenTimeLogic.categoryFor(
                        CHROME, "YouTube - Chrome")));
        check("chrome + github title is work",
                "work".equals(ScreenTimeLogic.categoryFor(
                        CHROME, "GitHub - Chrome")));
        check("word is work",
                "work".equals(ScreenTimeLogic.categoryFor(
                        "com.microsoft.office.word", "")));
        check("system ui is system",
                "system".equals(ScreenTimeLogic.categoryFor(SYSTEM, "")));
        check("unknown is other",
                "other".equals(ScreenTimeLogic.categoryFor("com.example.thing", "")));

        // 9. Summary: repeated content wins, status/UI noise is removed.
        e = new ArrayList<>();
        e.add(ev(at(d0, 14, 0), "app_fg", CHROME, "Budget - Chrome"));
        e.add(txt(at(d0, 14, 1), CHROME, "Budget - Chrome",
                "Q4 budget review\n9:41\n87%\nWi-Fi\nBack"));
        e.add(txt(at(d0, 14, 5), CHROME, "Budget - Chrome",
                "Q4 budget review\nProject Alpha details\nProject Alpha"));
        e.add(ev(at(d0, 14, 10), "app_bg", CHROME, ""));
        d = build(e, null, d0, d1);
        String summary = d.segments.get(0).summary;
        check("summary keeps repeated content", summary.contains("Q4 budget review"));
        check("summary drops clock", !summary.contains("9:41"));
        check("summary drops battery", !summary.contains("87%"));
        check("summary drops wifi", !summary.contains("Wi-Fi"));
        check("summary drops back", !summary.contains("Back"));
        check("summary is at most three lines", summary.split(" · ").length <= 3);

        // 10. Duration formatting.
        check("0m", "0m".equals(ScreenTimeLogic.fmtDuration(0)));
        check("<1m", "<1m".equals(ScreenTimeLogic.fmtDuration(30_000)));
        check("10m", "10m".equals(ScreenTimeLogic.fmtDuration(10 * 60_000L)));
        check("90m", "1h30m".equals(ScreenTimeLogic.fmtDuration(90 * 60_000L)));
        check("120m", "2h".equals(ScreenTimeLogic.fmtDuration(120 * 60_000L)));

        // 11. No accessibility events: UsageStats intervals become segments.
        ScreenTimeLogic.Usage u = new ScreenTimeLogic.Usage();
        u.screenOnMs = 30 * 60_000L;
        u.fg.add(new long[] {at(d0, 8, 0), at(d0, 8, 30)});
        u.fgPkg.add(CHROME);
        d = build(new ArrayList<>(), u, d0, d1);
        check("usage fallback makes one segment", d.segments.size() == 1);
        check("usage fallback is 30m", d.segments.get(0).ms() == 30 * 60_000L);
        check("usage fallback source", "usage".equals(d.segments.get(0).source));
        check("usage screen time kept", d.screenOnMs == 30 * 60_000L);

        // 12. Rollup: tracked, per-app, per-category, focus.
        e = new ArrayList<>();
        e.add(ev(at(d0, 9, 0), "app_fg", CHROME, "A"));
        e.add(ev(at(d0, 9, 10), "app_bg", CHROME, ""));
        e.add(ev(at(d0, 9, 20), "app_fg", CHROME, "B"));
        e.add(ev(at(d0, 9, 25), "app_bg", CHROME, ""));
        d = build(e, null, d0, d1);
        check("tracked sums segments", d.trackedMs == 15 * 60_000L);
        check("app total", d.appMs.get(CHROME) == 15 * 60_000L);
        check("category total", d.categoryMs.get("browsing") == 15 * 60_000L);
        check("focus is longest segment", d.focusMs == 10 * 60_000L);

        // 13. Hour buckets split at the boundary.
        e = new ArrayList<>();
        e.add(ev(at(d0, 9, 50), "app_fg", CHROME, "A"));
        e.add(ev(at(d0, 10, 10), "app_bg", CHROME, ""));
        d = build(e, null, d0, d1);
        check("hour 9 gets ten minutes", d.hourMs[9] == 10 * 60_000L);
        check("hour 10 gets ten minutes", d.hourMs[10] == 10 * 60_000L);

        // 14. A session crossing midnight is clipped to the day.
        e = new ArrayList<>();
        e.add(ev(d0 - 10 * 60_000L, "app_fg", CHROME, "Late"));
        e.add(ev(d0 + 10 * 60_000L, "app_bg", CHROME, ""));
        d = build(e, null, d0, d1);
        check("midnight clipped to ten minutes", d.segments.size() == 1
                && d.segments.get(0).ms() == 10 * 60_000L);
        check("midnight starts at zero", d.segments.get(0).start == d0);

        // 15. App totals filter system UI and sort by the larger source.
        ScreenTimeLogic.Usage u2 = new ScreenTimeLogic.Usage();
        u2.appMs.put(CHROME, 10 * 60_000L);
        u2.appMs.put(SYSTEM, 5 * 60_000L);
        d = build(new ArrayList<>(), u2, d0, d1);
        List<ScreenTimeLogic.AppTotal> totals =
                ScreenTimeLogic.appTotals(d, labels(CHROME, "Chrome"), 10);
        check("system ui filtered from app totals", totals.size() == 1);
        check("app total label", "Chrome".equals(totals.get(0).label));

        // 16. Empty day is safe.
        d = build(new ArrayList<>(), null, d0, d1);
        check("empty day has no segments", d.segments.isEmpty());
        check("empty day screen time is zero", d.screenOnMs == 0);

        // 17. Content-aware path: a successful frame's OCR feeds the summary.
        e = new ArrayList<>();
        e.add(ev(at(d0, 15, 0), "window", CHROME, ""));
        e.add(new ScreenTimeLogic.Ev(at(d0, 15, 0) + 10_000, "frame", CHROME, "",
                "Q4 budget review\nProject Alpha"));
        e.add(new ScreenTimeLogic.Ev(at(d0, 15, 0) + 40_000, "frame", CHROME, "",
                "Q4 budget review\nProject Alpha"));
        e.add(ev(at(d0, 15, 1), "screen_off", "", ""));
        d = build(e, null, d0, d1);
        check("frame OCR reaches summary",
                d.segments.get(0).summary.contains("Q4 budget review"));
        check("frame count is attached", d.segments.get(0).frames == 2);

        // 18. Secure-window text fallback (text only, no pixels) feeds summary.
        e = new ArrayList<>();
        e.add(ev(at(d0, 16, 0), "window", CHROME, ""));
        e.add(new ScreenTimeLogic.Ev(at(d0, 16, 0) + 5_000, "text", CHROME, "",
                "SECURE-PROBE-1234\nbalance hidden"));
        e.add(ev(at(d0, 16, 1), "screen_off", "", ""));
        d = build(e, null, d0, d1);
        check("secure text fallback reaches summary",
                d.segments.get(0).summary.contains("SECURE-PROBE-1234"));

        // 19. Consent gate: a queued write from before a pause/clear is stale.
        ScreenTimeGate gate = new ScreenTimeGate();
        long g1 = gate.generation();
        check("gate: valid with live consent", gate.valid(g1, true));
        check("gate: revoked consent is invalid", !gate.valid(g1, false));
        gate.invalidate();
        check("gate: clear invalidates old writes", !gate.valid(g1, true));
        long g2 = gate.generation();
        check("gate: new writes use the new generation", gate.valid(g2, true));
        check("gate: old generation stays invalid", !gate.valid(g1, true));

        // 19. Absolute frame budget: drop oldest until the total fits.
        check("budget: under cap drops none",
                ScreenTimeLogic.dropOldest(new long[] {10, 20, 30}, 100) == 0);
        check("budget: exact cap drops none",
                ScreenTimeLogic.dropOldest(new long[] {10, 20, 30}, 60) == 0);
        check("budget: drops the oldest first",
                ScreenTimeLogic.dropOldest(new long[] {10, 20, 30}, 55) == 1);
        check("budget: drops until it fits",
                ScreenTimeLogic.dropOldest(new long[] {10, 20, 30}, 25) == 3);
        check("budget: empty is safe",
                ScreenTimeLogic.dropOldest(new long[] {}, 10) == 0);

        // 20. Versioned consent: legacy flags are not in the signature at all,
        // so stale stContent/stFrames values cannot arm capture.
        check("consent: unshipped never arms",
                !ScreenTimeConsent.contentArmed(false, 1, 1));
        check("consent: no version never arms",
                !ScreenTimeConsent.contentArmed(true, 0, 1));
        check("consent: version 1 arms",
                ScreenTimeConsent.contentArmed(true, 1, 1));
        check("consent: OCR is a separate opt-in",
                !ScreenTimeConsent.ocrArmed(true, false)
                        && ScreenTimeConsent.ocrArmed(true, true));
        check("consent: secure text is a separate opt-in",
                !ScreenTimeConsent.secureTextArmed(true, false)
                        && ScreenTimeConsent.secureTextArmed(true, true));

        // 21. Capture guard: reject changed/locked/missing/pending requests.
        ScreenTimeCaptureGuard guard = new ScreenTimeCaptureGuard();
        long req = guard.begin("com.example.a");
        check("guard: same window valid", guard.valid(req, "com.example.a", true, true));
        check("guard: changed package rejected",
                !guard.valid(req, "com.example.b", true, true));
        check("guard: locked rejected", !guard.valid(req, "com.example.a", true, false));
        check("guard: screen off rejected",
                !guard.valid(req, "com.example.a", false, true));
        guard.invalidate();
        check("guard: invalidated pending callback rejected",
                !guard.valid(req, "com.example.a", true, true));
        check("guard: empty scope rejected", guard.begin("") == 0);
        check("guard: null scope rejected", guard.begin(null) == 0);
        long req2 = guard.begin("com.example.a");
        check("guard: new request valid", guard.valid(req2, "com.example.a", true, true));
        guard.done(req2);
        check("guard: completed callback rejected",
                !guard.valid(req2, "com.example.a", true, true));

        System.out.println("RESULT: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
JAVA

javac --release 17 -d "$T" \
  "$ROOT/src/ai/onezion/phoneclip/ScreenTimeLogic.java" \
  "$ROOT/src/ai/onezion/phoneclip/ScreenTimeGate.java" \
  "$ROOT/src/ai/onezion/phoneclip/ScreenTimeConsent.java" \
  "$ROOT/src/ai/onezion/phoneclip/ScreenTimeCaptureGuard.java" \
  "$T/ai/onezion/phoneclip/ScreenTimeTest.java"
java -cp "$T" ai.onezion.phoneclip.ScreenTimeTest
