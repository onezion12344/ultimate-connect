package ai.onezion.phoneclip;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;

/**
 * Share target: copy the shared file(s) into our own storage, put OUR content
 * URI on the phone clipboard (so any app can paste), and hand the same files to
 * the service for upload to the Mac.
 */
public class ShareActivity extends Activity {
    private static final long MAX_TOTAL = 200L * 1024 * 1024;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent intent = getIntent();
        ArrayList<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        } else {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) uris.add(uri);
        }
        if (uris.isEmpty()) {
            // Text-only share (links, snippets): no file to publish, just forward.
            if (!Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
                CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                if (text != null && text.length() > 0) {
                    shareText(intent, text);
                    return;
                }
            }
            finish();
            return;
        }
        toast("选择动作…");
        Actions.choose(this, uris, this::finish);
    }

    /** Forward a shared text/link over the same text-clip channel the 发送 tab uses. */
    private void shareText(Intent intent, CharSequence text) {
        CharSequence subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT);
        String payload = text.toString();
        if (subject != null && subject.length() > 0 && !subject.toString().equals(payload)) {
            payload = subject + "\n\n" + payload;
        }
        final String body = payload;
        toast("发送到 Mac…");
        new Thread(() -> {
            String msg;
            try {
                ClipService.sendText(this, body);
                msg = "已发送到 Mac（" + body.length() + " 字）";
            } catch (Exception e) {
                msg = "发送失败: " + e.getClass().getSimpleName();
            }
            String finalMsg = msg;
            runOnUiThread(() -> {
                toast(finalMsg);
                finish();
            });
        }, "share-text").start();
    }

    /** Copy into our storage (so the URI grant survives), set the phone clipboard, upload. */
    static boolean copyAndPublish(android.content.Context ctx, ArrayList<Uri> uris) throws Exception {
        java.io.File dir = new java.io.File(ctx.getFilesDir(), "share");
        dir.mkdirs();
        prune(dir);

        String stamp = String.valueOf(System.currentTimeMillis());
        ArrayList<String> paths = new ArrayList<>();
        ArrayList<String> mimes = new ArrayList<>();
        long total = 0;

        for (int i = 0; i < uris.size(); i++) {
            Uri uri = uris.get(i);
            String name = ClipService.displayName(ctx, uri);
            String mime = ClipService.mimeOf(ctx, uri);
            String stored = stamp + "-" + i + "-" + name;
            java.io.File dst = new java.io.File(dir, stored);
            try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(dst)) {
                if (in == null) throw new java.io.IOException("no stream for " + name);
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_TOTAL) {
                        dst.delete();
                        throw new java.io.IOException("超过 200 MB 上限");
                    }
                    out.write(buf, 0, n);
                }
            }
            paths.add(dst.getAbsolutePath());
            mimes.add(mime);
        }

        Uri first = shareUri(new java.io.File(paths.get(0)).getName());
        ClipData clip;
        if (paths.size() == 1) {
            clip = ClipData.newUri(ctx.getContentResolver(), "OneZion Connect", first);
        } else {
            String[] types = mimes.toArray(new String[0]);
            clip = new ClipData(new ClipDescription("OneZion Connect", types),
                    new ClipData.Item(first));
            for (int i = 1; i < paths.size(); i++) {
                clip.addItem(new ClipData.Item(
                        shareUri(new java.io.File(paths.get(i)).getName())));
            }
        }
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(ctx.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(clip);
        android.util.Log.i("PhoneClip", "clip set: " + clip.getItemCount() + " item(s)");

        Intent svc = new Intent(ctx, ClipService.class);
        svc.putExtra("action", "offer");
        svc.putStringArrayListExtra("paths", paths);
        svc.putStringArrayListExtra("mimes", mimes);
        return startServiceSafely(ctx, svc);
    }

    /** Android 12+ throws when a background context starts a foreground service. */
    static boolean startServiceSafely(android.content.Context ctx, Intent svc) {
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc);
            else ctx.startService(svc);
            return true;
        } catch (Exception e) {
            android.util.Log.w("PhoneClip", "startForegroundService failed, retrying", e);
            try {
                ctx.startService(svc);
                return true;
            } catch (Exception e2) {
                android.util.Log.w("PhoneClip", "service start failed", e2);
                return false;
            }
        }
    }

    /**
     * Content URI for a file under filesDir/share. Uri.Builder percent-encodes
     * the stored name, so ordinary display names containing spaces, '#', '?'
     * or '%' round-trip through ClipProvider instead of being parsed as a
     * fragment or query.
     */
    static Uri shareUri(String storedName) {
        return new Uri.Builder()
                .scheme("content")
                .authority(ClipProvider.AUTHORITY)
                .appendPath("share")
                .appendPath(storedName)
                .build();
    }

    /** Keep only the most recent shares; older clipboard files are unlikely to be pasted. */
    private static void prune(java.io.File dir) {
        java.io.File[] files = dir.listFiles();
        if (files == null || files.length < 12) return;
        java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = 8; i < files.length; i++) files[i].delete();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
