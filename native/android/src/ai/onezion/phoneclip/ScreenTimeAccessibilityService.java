package ai.onezion.phoneclip;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.hardware.HardwareBuffer;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Content-aware screen-time collector. It observes app switches only — window
 * content is deliberately NOT retrieved. The content source is
 * takeScreenshot(), whose result is the security gate:
 *
 *  - success: a non-protected frame is handed to the plugin for JPEG storage
 *    and optional local OCR;
 *  - failure (including FLAG_SECURE): nothing from that event is persisted.
 *
 * There is no accessibility-text queue, so a protected window cannot leak text
 * ahead of a screenshot result. Password fields never enter the picture because
 * no window tree is read at all. The service is inert until both the master
 * switch and the explicit content switch are on.
 */
public class ScreenTimeAccessibilityService extends AccessibilityService {
    static final String ACTION_CAPTURE_NOW = "ai.onezion.phoneclip.CAPTURE_NOW";
    private final ScreenTimeCaptureGuard guard = new ScreenTimeCaptureGuard();
    private Handler handler;
    private BroadcastReceiver captureReceiver;
    private long lastEventAt;
    private long lastFrameAt;
    private String lastPkg = "";
    private boolean probeTarget;
    private boolean screenshotBusy;
    private boolean failureLogged;
    private boolean secureTextLogged;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!ScreenTimePlugin.CONTENT_SHIPPED
                    || !Config.stOn(ScreenTimeAccessibilityService.this)
                    || !Config.stContent(ScreenTimeAccessibilityService.this)) {
                guard.invalidate();
                schedule(300_000L);
                return;
            }
            capture();
            schedule(nextDelay());
        }
    };

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        if (!ScreenTimePlugin.CONTENT_SHIPPED) return;
        ScreenTimePlugin.init(this);
        handler = new Handler(Looper.getMainLooper());
        captureReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (handler == null) return;
                // Let the Quick Settings shade collapse and the previous app
                // regain focus before capturing.
                handler.postDelayed(() -> {
                    if (Config.stOn(ScreenTimeAccessibilityService.this)
                            && Config.stContent(ScreenTimeAccessibilityService.this)) {
                        capture();
                    }
                }, 900L);
            }
        };
        IntentFilter filter = new IntentFilter(ACTION_CAPTURE_NOW);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(captureReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(captureReceiver, filter);
        }
        lastEventAt = System.currentTimeMillis();
        schedule(5_000L);
        ScreenTimePlugin.event(this, "service_on", "", "", "");
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!ScreenTimePlugin.CONTENT_SHIPPED) return;
        if (event == null || !Config.stOn(this) || !Config.stContent(this)) return;
        if (!screenOnAndUnlocked()) return;
        String pkg = event.getPackageName() == null ? "" : event.getPackageName().toString();
        if (pkg.isEmpty()) return;
        boolean probe = pkg.equals(getPackageName())
                && event.getClassName() != null
                && event.getClassName().toString().endsWith("SecureProbeActivity");
        if (pkg.equals(getPackageName()) && !probe) {
            lastPkg = pkg;
            probeTarget = false;
            guard.invalidate();
            return;
        }
        probeTarget = probe;
        if ("com.android.systemui".equals(pkg)) {
            lastPkg = pkg;
            probeTarget = false;
            guard.invalidate();
            return;
        }
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && event.getEventType() != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return;
        long now = System.currentTimeMillis();
        lastEventAt = now;
        // Any window change invalidates a capture that is waiting for its
        // callback: the pixels may no longer belong to the requested package.
        guard.invalidate();
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && (!pkg.equals(lastPkg) || probe)) {
            // Package only: no window title, no text (the secure-text fallback
            // is a separate opt-in and only runs after a failed screenshot).
            ScreenTimePlugin.event(this, "window", pkg, "", "");
            lastPkg = pkg;
            if (probe || now - lastFrameAt > 5_000L) capture();
        }
    }

    @Override public void onInterrupt() {}

    @Override public void onDestroy() {
        guard.invalidate();
        if (captureReceiver != null) {
            try { unregisterReceiver(captureReceiver); } catch (Throwable ignored) {}
            captureReceiver = null;
        }
        if (handler != null) handler.removeCallbacksAndMessages(null);
        ScreenTimePlugin.event(this, "service_off", "", "", "");
        super.onDestroy();
    }

    private void capture() {
        if (!ScreenTimePlugin.CONTENT_SHIPPED) return;
        if (Build.VERSION.SDK_INT < 30) return;
        if (!Config.stOn(this) || !Config.stContent(this)) return;
        if (screenshotBusy) return;
        if (!screenOnAndUnlocked()) return;
        if (lastPkg.isEmpty() || "com.android.systemui".equals(lastPkg)) return;
        if (getPackageName().equals(lastPkg) && !probeTarget) return;
        if (!batteryAllowsCapture()) return;
        final String requestedPkg = lastPkg;
        final long requestGeneration = guard.begin(requestedPkg);
        if (requestGeneration == 0) return;

        screenshotBusy = true;
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(),
                    new TakeScreenshotCallback() {
                        @Override public void onSuccess(ScreenshotResult result) {
                            if (!guard.valid(requestGeneration, lastPkg,
                                    screenOnAndUnlocked(), true)) {
                                try { result.getHardwareBuffer().close(); }
                                catch (Throwable ignored) {}
                                guard.done(requestGeneration);
                                screenshotBusy = false;
                                return;
                            }
                            Bitmap copy = null;
                            HardwareBuffer buffer = result.getHardwareBuffer();
                            try {
                                ColorSpace cs = result.getColorSpace();
                                Bitmap hw = Bitmap.wrapHardwareBuffer(buffer, cs);
                                if (hw != null) {
                                    copy = hw.copy(Bitmap.Config.ARGB_8888, false);
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                try { buffer.close(); } catch (Throwable ignored) {}
                                screenshotBusy = false;
                            }
                            if (copy == null) {
                                guard.done(requestGeneration);
                                return;
                            }
                            // Some ROMs return a near-black frame instead of
                            // ERROR_TAKE_SCREENSHOT_SECURE_WINDOW. Treat that as
                            // the same signal; never store the blank frame.
                            if (isBlank(copy)) {
                                secureTextFallback(requestedPkg, requestGeneration);
                                guard.done(requestGeneration);
                                lastFrameAt = System.currentTimeMillis();
                                copy.recycle();
                                return;
                            }
                            guard.done(requestGeneration);
                            lastFrameAt = System.currentTimeMillis();
                            ScreenTimePlugin.frame(
                                    ScreenTimeAccessibilityService.this, copy,
                                    requestedPkg, "");
                        }

                        @Override public void onFailure(int errorCode) {
                            // PoC text fallback: FLAG_SECURE blocks pixels, not
                            // the accessibility tree. Only on the secure-window
                            // error, only with the separate opt-in, and only if
                            // the request window is still current. Text only.
                            if (errorCode == AccessibilityService
                                    .ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                                secureTextFallback(requestedPkg, requestGeneration);
                            }
                            guard.done(requestGeneration);
                            screenshotBusy = false;
                            // Fail closed for pixels: no frame and no OCR.
                            if (!failureLogged) {
                                failureLogged = true;
                                android.util.Log.i("PhoneClip",
                                        "screentime: screenshot skipped (" + errorCode + ")");
                            }
                        }
                    });
        } catch (Throwable e) {
            guard.done(requestGeneration);
            screenshotBusy = false;
        }
    }

    /** Text-only fallback; runs only after a secure/blank screenshot result. */
    private void secureTextFallback(String pkg, long requestGeneration) {
        if (!Config.stSecureText(this)) return;
        if (!guard.valid(requestGeneration, lastPkg, screenOnAndUnlocked(), true)) return;
        String text = extractText(getRootInActiveWindow());
        if (text.isEmpty()) return;
        ScreenTimePlugin.event(this, "text", pkg, "", text);
        if (!secureTextLogged) {
            secureTextLogged = true;
            // Length only: never log captured content.
            android.util.Log.i("PhoneClip",
                    "screentime: secure text fallback chars=" + text.length());
        }
    }

    /** Near-black whole-display frame: a secure window returned blank. */
    private boolean isBlank(Bitmap bmp) {
        try {
            Bitmap s = Bitmap.createScaledBitmap(bmp, 32, 32, true);
            int[] px = new int[32 * 32];
            s.getPixels(px, 0, 32, 0, 0, 32, 32);
            if (s != bmp) s.recycle();
            long sum = 0;
            int bright = 0;
            for (int p : px) {
                int g = (android.graphics.Color.red(p) * 299
                        + android.graphics.Color.green(p) * 587
                        + android.graphics.Color.blue(p) * 114) / 1000;
                sum += g;
                if (g > 32) bright++;
            }
            double mean = sum / (double) px.length;
            return mean < 4.0 && bright < 8;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Bounded text dump for the secure-window fallback; password nodes skipped. */
    private String extractText(AccessibilityNodeInfo root) {
        if (root == null) return "";
        StringBuilder sb = new StringBuilder();
        java.util.ArrayList<AccessibilityNodeInfo> stack = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> depth = new java.util.ArrayList<>();
        stack.add(root);
        depth.add(0);
        int nodes = 0;
        while (!stack.isEmpty() && nodes < 220 && sb.length() < 2_000) {
            AccessibilityNodeInfo node = stack.remove(stack.size() - 1);
            int d = depth.remove(depth.size() - 1);
            nodes++;
            try {
                if (!node.isPassword()) {
                    append(sb, node.getText());
                    append(sb, node.getContentDescription());
                }
                if (d < 18) {
                    for (int i = 0; i < node.getChildCount(); i++) {
                        AccessibilityNodeInfo child = node.getChild(i);
                        if (child != null) {
                            stack.add(child);
                            depth.add(d + 1);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return sb.toString().trim();
    }

    private void append(StringBuilder sb, CharSequence text) {
        if (text == null) return;
        String s = text.toString().trim();
        if (s.isEmpty() || sb.length() + s.length() > 2_000) return;
        if (sb.length() > 0) sb.append('\n');
        sb.append(s);
    }

    private boolean screenOnAndUnlocked() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return pm != null && pm.isInteractive() && km != null && !km.isKeyguardLocked();
    }

    /** Screenshots are the expensive part; stop them below 15% unless charging. */
    private boolean batteryAllowsCapture() {
        try {
            Intent status = registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (status == null) return true;
            int plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            if (plugged != 0) return true;
            int level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            if (level < 0 || scale <= 0) return true;
            return level * 100 / scale >= 15;
        } catch (Throwable e) {
            return true;
        }
    }

    private long nextDelay() {
        long base = Math.max(5, Config.stInterval(this)) * 1000L;
        long idle = System.currentTimeMillis() - lastEventAt;
        if (idle > base * 3) return Math.max(base * 4, 60_000L);
        return base;
    }

    private void schedule(long delay) {
        if (handler == null) return;
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, Math.max(2_000L, delay));
    }
}
