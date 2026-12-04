package ai.onezion.phoneclip;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.util.Log;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/**
 * Bridge to a Shizuku UserService that runs as the shell user.
 *
 * Shizuku is the only way a normal app on this phone can execute a command
 * with uid 2000 without root: the server is started once over adb (or wireless
 * debugging), and apps it authorizes can bind a UserService that runs their
 * own code in that identity. Nothing here works when Shizuku is not running;
 * every failure is reported back to the caller instead of being swallowed.
 */
final class ShizukuBridge {
    private static final String TAG = "PhoneClip";
    private static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
    /** Bump when ExecService changes so a running UserService is replaced. */
    private static final int USER_SERVICE_VERSION = 1;
    private static final int BIND_TIMEOUT_MS = 6000;

    private static final Object LOCK = new Object();
    private static IExec service;
    private static boolean listenerAdded;

    private ShizukuBridge() {}

    static boolean installed(Context c) {
        try {
            c.getPackageManager().getPackageInfo(SHIZUKU_PKG, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean running() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean permitted() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Call from an Activity; the result arrives on the Shizuku listeners. */
    static void requestPermission(int requestCode) {
        try {
            Shizuku.requestPermission(requestCode);
        } catch (Throwable t) {
            Log.w(TAG, "shizuku requestPermission failed", t);
        }
    }

    /**
     * Runs one allowlisted argv as the shell user.
     *
     * @return the UserService's JSON result, or a local JSON error. Never null.
     */
    static String exec(Context c, String[] argv, int timeoutMs) {
        if (!installed(c)) return error("shizuku not installed");
        if (!running()) return error("shizuku not running");
        if (!permitted()) return error("shizuku permission not granted");

        IExec svc = bind(c);
        if (svc == null) return error("shizuku service unavailable");
        try {
            String res = svc.exec(argv, timeoutMs);
            return res == null ? error("empty result") : res;
        } catch (Throwable t) {
            Log.w(TAG, "shizuku exec failed", t);
            synchronized (LOCK) {
                service = null;
            }
            return error("exec failed: " + t.getClass().getSimpleName());
        }
    }

    private static IExec bind(Context c) {
        synchronized (LOCK) {
            if (service != null) return service;
            if (!listenerAdded) {
                listenerAdded = true;
                Shizuku.addBinderDeadListener(() -> {
                    synchronized (LOCK) {
                        service = null;
                    }
                });
            }
        }
        // Shizuku posts onServiceConnected to the main looper, so LOCK must not be
        // held while waiting: the main thread would block in the callback and the
        // wait would always time out on the first bind.
        final CountDownLatch latch = new CountDownLatch(1);
        final ServiceConnection conn = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                synchronized (LOCK) {
                    service = IExec.Stub.asInterface(binder);
                }
                latch.countDown();
            }

            @Override public void onServiceDisconnected(ComponentName name) {
                synchronized (LOCK) {
                    service = null;
                }
            }
        };
        try {
            Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                    new ComponentName(c.getPackageName(), ExecService.class.getName()))
                    .daemon(false)
                    .processNameSuffix("exec")
                    .debuggable(false)
                    .version(USER_SERVICE_VERSION);
            Shizuku.bindUserService(args, conn);
            if (!latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "shizuku bind timed out");
            }
        } catch (Throwable t) {
            Log.w(TAG, "shizuku bind failed", t);
            return null;
        }
        synchronized (LOCK) {
            return service;
        }
    }

    private static String error(String msg) {
        return "{\"code\":-1,\"out\":\"\",\"err\":\"" + msg.replace("\"", "'") + "\"}";
    }
}
