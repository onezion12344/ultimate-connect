package ai.onezion.phoneclip;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.ExifInterface;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Android implementation of the read-only MCP tools.
 *
 * Every method runs on McpHandler's worker threads, never the main thread.
 * Nothing here writes, deletes, executes, reads the clipboard, or touches the
 * inference engine. MediaStore is queried read-only; transcripts come from the
 * app's own checkpoint store.
 */
final class PhoneTools implements McpHandler.Backend {
    private final Context ctx;

    PhoneTools(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    private File root() {
        File f = Environment.getExternalStorageDirectory();
        return f != null ? f : new File(PhoneFiles.ROOT_PATH);
    }

    @Override public JSONObject status() throws Exception {
        JSONObject o = new JSONObject();
        o.put("model", Build.MODEL == null ? "Android" : Build.MODEL);
        o.put("inference_model", ModelCatalog.S1_ID);
        o.put("android", Build.VERSION.RELEASE == null ? "" : Build.VERSION.RELEASE);
        o.put("app_version", appVersion());

        BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
        int battery = -1;
        boolean charging = false;
        if (bm != null) {
            battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            charging = bm.isCharging();
        }
        o.put("battery", battery);
        o.put("charging", charging);

        String[] presence = Devices.presenceNow(ctx);
        JSONObject screen = new JSONObject().put("state", presence[0]);
        try {
            screen.put("since", Long.parseLong(presence[1]));
        } catch (NumberFormatException e) {
            screen.put("since", 0);
        }
        o.put("screen", screen);
        o.put("network", networkType());
        o.put("clip_service_running", ClipService.isRunning(ctx));
        o.put("all_files_access", allFilesAccess());
        return o;
    }

    @Override public JSONObject listFiles(String path, int limit) throws Exception {
        PhoneFiles.Listing listing = PhoneFiles.list(root(), path, limit);
        JSONArray entries = new JSONArray();
        for (PhoneFiles.Entry e : listing.entries) {
            entries.put(new JSONObject()
                    .put("name", e.name)
                    .put("dir", e.dir)
                    .put("size", e.size)
                    .put("modified", e.modified));
        }
        return new JSONObject()
                .put("path", path)
                .put("entries", entries)
                .put("total", listing.total)
                .put("truncated", listing.truncated);
    }

    @Override public McpHandler.FilePayload file(String path) throws Exception {
        File f = PhoneFiles.resolve(root(), path);
        if (!f.exists()) throw new FileNotFoundException("not found: " + path);
        if (!f.isFile()) throw new PhoneFiles.Denied("not a regular file");
        long size = f.length();
        String mime = PhoneFiles.mimeOf(f.getName());
        JSONObject json = new JSONObject()
                .put("path", f.getAbsolutePath())
                .put("size", size)
                .put("mime", mime)
                .put("modified", f.lastModified());

        JSONArray leading = new JSONArray();
        String choice = PhoneRules.inlineChoice(mime, size);
        if (PhoneRules.INLINE_IMAGE.equals(choice)) {
            byte[] data = readUpTo(f, PhoneFiles.MAX_IMAGE_INLINE);
            leading.put(new JSONObject()
                    .put("type", "image")
                    .put("data", Base64.getEncoder().encodeToString(data))
                    .put("mimeType", mime));
        } else if (PhoneRules.INLINE_TEXT.equals(choice)) {
            byte[] data = readUpTo(f, PhoneFiles.MAX_TEXT_INLINE);
            if (PhoneFiles.isUtf8Text(data, data.length)) {
                leading.put(new JSONObject()
                        .put("type", "text")
                        .put("text", new String(data, StandardCharsets.UTF_8)));
            } else {
                json.put("download_url", downloadUrl(f));
            }
        } else {
            json.put("download_url", downloadUrl(f));
        }

        McpHandler.FilePayload payload = new McpHandler.FilePayload();
        payload.json = json;
        payload.leading = leading.length() == 0 ? null : leading;
        return payload;
    }

    @Override public JSONObject listPhotos(int limit, long since) throws Exception {
        JSONArray photos = new JSONArray();
        Uri base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String rel = MediaStore.MediaColumns.RELATIVE_PATH;
        String[] projection = {
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.DISPLAY_NAME,
                rel,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.DATE_TAKEN,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.WIDTH,
                MediaStore.MediaColumns.HEIGHT};
        String date = MediaStore.MediaColumns.DATE_ADDED;
        String selection = PhoneRules.photoSelection(rel, date, since > 0);
        String[] args = PhoneRules.photoArgs(since);
        String sort = PhoneRules.photoSort(date, MediaStore.MediaColumns._ID);
        try (android.database.Cursor c = ctx.getContentResolver().query(
                base, projection, selection, args, sort)) {
            if (c != null) {
                while (c.moveToNext() && photos.length() < limit) {
                    String name = c.getString(2);
                    String path = c.getString(1);
                    if (path == null || path.isEmpty()) path = joinPath(c.getString(3), name);
                    long taken = c.getLong(5);
                    taken = taken > 0 ? taken / 1000 : c.getLong(4);
                    photos.put(new JSONObject()
                            .put("path", path)
                            .put("name", name == null ? "" : name)
                            .put("taken", taken)
                            .put("size", c.getLong(6))
                            .put("width", c.getInt(7))
                            .put("height", c.getInt(8)));
                }
            }
        }
        return new JSONObject().put("photos", photos).put("count", photos.length());
    }

    @Override public McpHandler.ImagePayload photo(String path, int maxPx) throws Exception {
        File f = PhoneFiles.resolve(root(), path);
        if (!f.isFile()) throw new FileNotFoundException("not found: " + path);

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
        int width = bounds.outWidth;
        int height = bounds.outHeight;
        if (width <= 0 || height <= 0) throw new Exception("cannot decode image");

        int sample = PhoneFiles.sampleSize(width, height, maxPx);
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap decoded = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        if (decoded == null) throw new Exception("cannot decode image");

        int decodedW = decoded.getWidth();
        int decodedH = decoded.getHeight();
        float scale = Math.min(1f, maxPx / (float) Math.max(decodedW, decodedH));
        Bitmap out = decoded;
        if (scale < 1f) {
            out = Bitmap.createScaledBitmap(decoded,
                    Math.max(1, Math.round(decodedW * scale)),
                    Math.max(1, Math.round(decodedH * scale)), true);
            if (out != decoded) decoded.recycle();
        }
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        out.compress(Bitmap.CompressFormat.JPEG, 88, jpeg);
        int outW = out.getWidth();
        int outH = out.getHeight();
        out.recycle();

        JSONObject json = new JSONObject()
                .put("path", f.getAbsolutePath())
                .put("size", f.length())
                .put("mime", "image/jpeg")
                .put("modified", f.lastModified())
                .put("taken", exifDate(f))
                .put("max_px", maxPx)
                .put("width", outW)
                .put("height", outH);
        McpHandler.ImagePayload payload = new McpHandler.ImagePayload();
        payload.json = json;
        payload.jpeg = jpeg.toByteArray();
        return payload;
    }

    @Override public JSONObject listTranscripts(int limit) throws Exception {
        List<TranscriptStore.Record> records = TranscriptStore.recent(ctx, limit);
        JSONArray out = new JSONArray();
        for (TranscriptStore.Record r : records) {
            out.put(new JSONObject()
                    .put("id", r.id)
                    .put("title", r.displayName)
                    .put("created", r.createdAt)
                    .put("duration", r.durationMs)
                    .put("chars", transcriptText(r).length()));
        }
        return new JSONObject().put("transcripts", out).put("count", out.length());
    }

    @Override public JSONObject transcript(String id) throws Exception {
        TranscriptStore.Record r = TranscriptStore.load(ctx, id);
        if (r == null) throw new FileNotFoundException("transcript not found: " + id);
        String full = transcriptText(r);
        String text = PhoneFiles.capUtf8(full, PhoneFiles.MAX_TRANSCRIPT_BYTES);
        return new JSONObject()
                .put("id", r.id)
                .put("title", r.displayName)
                .put("created", r.createdAt)
                .put("duration", r.durationMs)
                .put("text", text)
                .put("truncated", text.length() < full.length());
    }

    @Override public JSONObject listNotifications(int limit) throws Exception {
        if (!Config.notifFeedOn(ctx)) {
            throw new IllegalStateException(
                    "Notification feed is off. Turn it on in the app's settings.");
        }
        JSONArray out = new JSONArray();
        for (NotificationFeed.Entry e : NotificationFeed.shared().recent(limit)) {
            JSONObject o = new JSONObject().put("app", e.app).put("pkg", e.pkg);
            if (e.title != null) o.put("title", e.title);
            if (e.text != null) o.put("text", e.text);
            out.put(o.put("at", e.at));
        }
        return new JSONObject().put("notifications", out).put("count", out.length());
    }

    @Override public McpHandler.StreamPayload stream(String path) throws Exception {
        File f = PhoneFiles.resolve(root(), path);
        if (!f.isFile()) throw new FileNotFoundException("not found: " + path);
        McpHandler.StreamPayload payload = new McpHandler.StreamPayload();
        payload.file = f;
        payload.mime = PhoneFiles.mimeOf(f.getName());
        payload.size = f.length();
        return payload;
    }

    // ---- helpers ------------------------------------------------------------

    private String appVersion() {
        try {
            return ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    private boolean allFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private String networkType() {
        ConnectivityManager cm =
                (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return "none";
        Network network = cm.getActiveNetwork();
        if (network == null) return "none";
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        if (caps == null) return "none";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return "vpn";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "cellular";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "ethernet";
        return "other";
    }

    private String joinPath(String relative, String name) {
        String base = root().getAbsolutePath();
        String leaf = name == null ? "" : name;
        if (relative == null || relative.isEmpty()) return base + "/" + leaf;
        if (relative.endsWith("/")) return base + "/" + relative + leaf;
        return base + "/" + relative + "/" + leaf;
    }

    private static String downloadUrl(File f) {
        try {
            return "/v1/phone/file?path="
                    + java.net.URLEncoder.encode(f.getAbsolutePath(), "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return "/v1/phone/file?path=";
        }
    }

    private static String exifDate(File f) {
        try {
            ExifInterface exif = new ExifInterface(f.getAbsolutePath());
            String value = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
            if (value == null || value.isEmpty()) {
                value = exif.getAttribute(ExifInterface.TAG_DATETIME);
            }
            return value == null ? "" : value;
        } catch (Exception e) {
            return "";
        }
    }

    private static String transcriptText(TranscriptStore.Record r) {
        StringBuilder sb = new StringBuilder();
        for (TranscriptFormat.Segment segment : r.segments) {
            String text = segment.text;
            if (text == null || text.isEmpty()) {
                StringBuilder subs = new StringBuilder();
                for (TranscriptFormat.Sub sub : segment.subs) {
                    if (sub.text == null || sub.text.isEmpty()) continue;
                    if (subs.length() > 0) subs.append(' ');
                    subs.append(sub.text);
                }
                text = subs.toString();
            }
            if (text.isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(text);
        }
        return sb.toString();
    }

    private static byte[] readUpTo(File f, long max) throws IOException {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            long left = max;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
            return out.toByteArray();
        }
    }
}
