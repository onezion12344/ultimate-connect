package ai.onezion.phoneclip;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.provider.Settings;

/**
 * The Android usage tier: foreground app durations, screen-on time and unlock
 * count from UsageStatsManager. This is the only collector in the metadata-only
 * release.
 *
 * PACKAGE_USAGE_STATS is a special access grant, not a runtime permission. The
 * user must flip it in Settings; without it queryEvents returns nothing.
 */
final class ScreenTimeUsage {
    private ScreenTimeUsage() {}

    static boolean hasAccess(Context c) {
        try {
            AppOpsManager ops = (AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
            if (ops == null) return false;
            int mode;
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(), c.getPackageName());
            } else {
                mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(), c.getPackageName());
            }
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    static void openSettings(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception ignored) {}
    }

    /**
     * Replay UsageEvents for [from, to]. Events are queried from six hours
     * earlier so an app that was already foreground at midnight is still
     * credited from midnight onward, then every interval is clipped to the day.
     */
    static ScreenTimeLogic.Usage collect(Context c, long from, long to) {
        ScreenTimeLogic.Usage out = new ScreenTimeLogic.Usage();
        if (!hasAccess(c) || to <= from) return out;
        UsageStatsManager usm =
                (UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return out;

        long queryFrom = Math.max(0, from - 6L * 3_600_000L);
        UsageEvents events;
        try {
            events = usm.queryEvents(queryFrom, to);
        } catch (Exception e) {
            return out;
        }
        if (events == null) return out;

        UsageEvents.Event e = new UsageEvents.Event();
        boolean screen = false;
        long screenStart = 0;
        String fgPkg = "";
        String fgClass = "";
        long fgStart = 0;
        long fgTotal = 0;

        while (events.getNextEvent(e)) {
            long ts = e.getTimeStamp();
            int type = e.getEventType();
            String pkg = e.getPackageName() == null ? "" : e.getPackageName();
            String cls = e.getClassName() == null ? "" : e.getClassName();

            if (type == UsageEvents.Event.SCREEN_INTERACTIVE) {
                if (!screen) {
                    screen = true;
                    screenStart = ts;
                }
            } else if (type == UsageEvents.Event.SCREEN_NON_INTERACTIVE
                    || type == UsageEvents.Event.DEVICE_SHUTDOWN) {
                if (screen) {
                    addScreen(out, screenStart, ts, from, to);
                    screen = false;
                }
                if (!fgPkg.isEmpty()) {
                    fgTotal += closeFg(out, fgPkg, fgStart, ts, from, to);
                    fgPkg = "";
                    fgClass = "";
                }
            } else if (type == UsageEvents.Event.KEYGUARD_HIDDEN) {
                if (ts >= from && ts <= to) out.unlocks++;
            } else if (type == UsageEvents.Event.ACTIVITY_RESUMED
                    || type == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                if (!fgPkg.isEmpty() && !fgPkg.equals(pkg)) {
                    fgTotal += closeFg(out, fgPkg, fgStart, ts, from, to);
                    fgPkg = "";
                    fgClass = "";
                }
                if (fgPkg.isEmpty()) {
                    fgPkg = pkg;
                    fgStart = ts;
                    if (ts >= from && ts <= to) {
                        out.appOpens.merge(pkg, 1, Integer::sum);
                        if (out.firstUse == 0 || ts < out.firstUse) out.firstUse = ts;
                        if (ts > out.lastUse) out.lastUse = ts;
                    }
                }
                if (!cls.isEmpty()) fgClass = cls;
            } else if (type == UsageEvents.Event.ACTIVITY_PAUSED
                    || type == UsageEvents.Event.MOVE_TO_BACKGROUND) {
                if (!fgPkg.isEmpty() && fgPkg.equals(pkg)
                        && (fgClass.isEmpty() || cls.isEmpty() || cls.equals(fgClass))) {
                    fgTotal += closeFg(out, fgPkg, fgStart, ts, from, to);
                    fgPkg = "";
                    fgClass = "";
                }
            }
        }

        if (screen) addScreen(out, screenStart, to, from, to);
        if (!fgPkg.isEmpty()) fgTotal += closeFg(out, fgPkg, fgStart, to, from, to);

        // Some ROMs do not emit SCREEN_INTERACTIVE consistently. If the screen
        // total is empty, the foreground sum is the best lower bound we have.
        if (out.screenOnMs == 0) out.screenOnMs = fgTotal;
        if (out.hourSum() == 0 && out.screenOnMs > 0) {
            for (int i = 0; i < out.fg.size(); i++) {
                long[] iv = out.fg.get(i);
                ScreenTimeLogic.addHours(out.hourMs, iv[0], iv[1]);
            }
        }
        return out;
    }

    private static void addScreen(ScreenTimeLogic.Usage out, long start, long end,
                                  long from, long to) {
        long ms = ScreenTimeLogic.overlap(start, end, from, to);
        if (ms <= 0) return;
        out.screenOnMs += ms;
        long s = Math.max(start, from);
        long e = Math.min(end, to);
        ScreenTimeLogic.addHours(out.hourMs, s, e);
    }

    private static long closeFg(ScreenTimeLogic.Usage out, String pkg, long start,
                                long end, long from, long to) {
        long ms = ScreenTimeLogic.overlap(start, end, from, to);
        if (ms <= 0 || pkg.isEmpty()) return 0;
        long s = Math.max(start, from);
        long e = Math.min(end, to);
        out.appMs.merge(pkg, ms, Long::sum);
        out.fg.add(new long[] {s, e});
        out.fgPkg.add(pkg);
        return ms;
    }
}
