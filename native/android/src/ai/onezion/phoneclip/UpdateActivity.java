package ai.onezion.phoneclip;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;

/** Installs a downloaded APK via PackageInstaller; usable from both the UI and the service. */
public class UpdateActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Toast.makeText(this, "正在获取更新…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                Update.Info info = Update.latest(this);
                if (info == null) {
                    done("没有可用的发布版本");
                    return;
                }
                String installed = Update.installed(this);
                if (!Update.isNewer(info.version, installed)) {
                    done("已是最新版本 " + installed);
                    return;
                }
                File apk = Update.download(this, info);
                install(this, apk, this::done);
            } catch (Exception e) {
                done("更新失败: " + e.getClass().getSimpleName());
            }
        }, "update").start();
    }

    /** Shared install path. {@code onResult} receives a short user-facing status message. */
    static void install(Context ctx, File apk, java.util.function.Consumer<String> onResult) {
        if (!apk.isFile() || apk.length() == 0) {
            onResult.accept("下载失败");
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !ctx.getPackageManager().canRequestPackageInstalls()) {
            onResult.accept("请先允许 OneZion Clip 安装应用");
            if (ctx instanceof Activity) {
                try {
                    ctx.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            android.net.Uri.parse("package:" + ctx.getPackageName())));
                } catch (Exception ignored) {}
            }
            return;
        }
        new Thread(() -> writeSession(ctx, apk, onResult), "update-install").start();
    }

    private static void writeSession(Context ctx, File apk,
                                     java.util.function.Consumer<String> onResult) {
        PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.Session session = null;
        int sessionId = -1;
        try {
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(ctx.getPackageName());
            sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);
            try (OutputStream out = session.openWrite("base.apk", 0, apk.length());
                 FileInputStream in = new FileInputStream(apk)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                session.fsync(out);
            }
            Intent callback = new Intent(ctx, InstallResultReceiver.class);
            PendingIntent pending = PendingIntent.getBroadcast(ctx, sessionId, callback,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            session.commit(pending.getIntentSender());
            session.close();
            session = null;
            apk.delete();
            onResult.accept("安装已提交");
        } catch (Exception e) {
            if (session != null) {
                try { session.abandon(); } catch (Exception ignored) {}
                try { session.close(); } catch (Exception ignored) {}
            }
            if (sessionId >= 0) {
                try { installer.abandonSession(sessionId); } catch (Exception ignored) {}
            }
            onResult.accept("安装失败: " + e.getClass().getSimpleName());
        }
    }

    private void done(String msg) {
        runOnUiThread(() -> {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            finish();
        });
    }
}
