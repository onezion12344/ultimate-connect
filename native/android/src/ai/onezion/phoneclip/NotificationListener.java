/*
 * Adapted from Phone-MCP (https://github.com/Mirochill/Phone-MCP, commit 7a74e71),
 * Copyright (c) 2026 Mirochill, MIT License. Changes: read-only, filtered through
 * NotificationFeed.
 */
package ai.onezion.phoneclip;

import android.app.Notification;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/**
 * Read-only notification feed source. Each posted notification is reduced to
 * title, text, app label and the ongoing flag, then passed through
 * {@link NotificationFeed#admit}, which drops verification codes, ongoing and
 * system entries, and strips messaging apps. Admitted entries go into the
 * process-wide in-memory ring and nowhere else: no disk, no log, no network.
 *
 * This class never replies to, dismisses, snoozes or opens a notification, and
 * never reads action or reply handles.
 */
public final class NotificationListener extends NotificationListenerService {

    /** Same bounded extras reader as Phone-MCP: a missing extra is "". */
    private static String text(Bundle extras, String key) {
        if (extras == null) return "";
        CharSequence value = extras.getCharSequence(key);
        if (value == null) return "";
        String result = value.toString();
        return result.substring(0, Math.min(1024, result.length()));
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || !Config.notifFeedOn(this)) return;
        try {
            Notification n = sbn.getNotification();
            if (n == null) return;
            String pkg = sbn.getPackageName();
            boolean ongoing = sbn.isOngoing();
            Bundle extras = n.extras;
            NotificationFeed.Entry entry = NotificationFeed.admit(
                    pkg,
                    appLabel(pkg),
                    text(extras, Notification.EXTRA_TITLE),
                    text(extras, Notification.EXTRA_TEXT),
                    sbn.getPostTime(),
                    ongoing);
            if (entry != null) NotificationFeed.shared().add(entry);
        } catch (RuntimeException ignored) {
            // Never log: the exception text could carry notification content.
        }
    }

    private String appLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(info);
            return label == null ? pkg : label.toString();
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return pkg;
        }
    }

    @Override
    public void onListenerDisconnected() {
        // Access revoked: forget what was collected.
        NotificationFeed.shared().clear();
    }
}
