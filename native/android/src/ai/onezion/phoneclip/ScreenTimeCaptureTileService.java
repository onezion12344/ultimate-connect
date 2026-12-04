package ai.onezion.phoneclip;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.TileService;

/**
 * Quick Settings shortcut: take one snapshot of the current app. The
 * transparent CaptureNowActivity finishes immediately, the previous app
 * returns to the foreground, and the accessibility service runs the normal
 * screenshot -> blank/secure text fallback path.
 */
public class ScreenTimeCaptureTileService extends TileService {
    @Override public void onClick() {
        try {
            Intent i = new Intent(this, CaptureNowActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Build.VERSION.SDK_INT >= 34) {
                PendingIntent pi = PendingIntent.getActivity(this, 0, i,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                startActivityAndCollapse(pi);
            } else {
                startActivityAndCollapse(i);
            }
        } catch (Throwable ignored) {
        }
    }
}
