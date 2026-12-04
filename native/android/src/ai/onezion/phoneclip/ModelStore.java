package ai.onezion.phoneclip;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.function.BooleanSupplier;

/** Download/resume/verify/import/delete under an app-private directory. */
final class ModelStore {
    interface Progress {
        /** Return false to pause; the .part file is kept for resume. */
        boolean onProgress(long done, long total);
    }

    static final class MeteredException extends Exception {
        MeteredException() { super("等待 Wi-Fi"); }
    }

    static final class PausedException extends Exception {
        PausedException() { super("下载已暂停"); }
    }

    static final class VerifyException extends Exception {
        VerifyException() { super("模型校验失败"); }
    }

    private static final long REPORT_INTERVAL_MS = 1000;

    private final File dir;
    private final ModelEntry entry;

    ModelStore(File dir, ModelEntry entry) {
        this.dir = dir;
        this.entry = entry;
    }

    File file() { return new File(dir, entry.fileName); }

    File part() { return new File(dir, entry.fileName + ".part"); }

    boolean isInstalled() {
        File f = file();
        return f.isFile() && f.length() == entry.sizeBytes;
    }

    void download(boolean allowMetered, BooleanSupplier metered, Progress p) throws Exception {
        if (isInstalled()) return;
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建模型目录");
        long need = entry.sizeBytes + entry.sizeBytes / 5;
        if (dir.getUsableSpace() > 0 && dir.getUsableSpace() < need) {
            throw new IOException("存储空间不足");
        }
        if (!allowMetered && metered != null && metered.getAsBoolean()) {
            throw new MeteredException();
        }

        File part = part();
        long have = part.isFile() ? part.length() : 0;
        if (have > entry.sizeBytes) {
            part.delete();
            have = 0;
        }

        HttpURLConnection c = (HttpURLConnection) new URL(entry.downloadUrl).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setUseCaches(false);
        c.setRequestProperty("User-Agent", "phoneclip/1.4");
        if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
        int code = c.getResponseCode();
        if (code == 416) {
            c.disconnect();
            part.delete();
            throw new IOException("断点无效，请重试");
        }
        if (code != 200 && code != 206) {
            c.disconnect();
            throw new IOException("HTTP " + code);
        }
        boolean append = code == 206 && have > 0;
        if (code == 206) {
            long total = totalFrom(c.getHeaderField("Content-Range"));
            if (total >= 0 && total != entry.sizeBytes) {
                c.disconnect();
                part.delete();
                throw new IOException("服务器文件大小不符");
            }
        } else {
            have = 0;
        }

        long done = have;
        long last = 0;
        try (FileOutputStream out = new FileOutputStream(part, append)) {
            InputStream in = c.getInputStream();
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                if (p != null && now - last >= REPORT_INTERVAL_MS) {
                    last = now;
                    if (!p.onProgress(done, entry.sizeBytes)) throw new PausedException();
                }
            }
        } finally {
            c.disconnect();
        }
        if (done != entry.sizeBytes) throw new IOException("下载不完整");
        if (!sha256Of(part).equalsIgnoreCase(entry.sha256)) {
            part.delete();
            throw new VerifyException();
        }
        if (!part.renameTo(file())) throw new IOException("无法重命名模型文件");
        if (p != null) p.onProgress(entry.sizeBytes, entry.sizeBytes);
    }

    void importFrom(InputStream in, Progress p) throws Exception {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建模型目录");
        File part = part();
        long done = 0;
        long last = 0;
        try (InputStream src = in; FileOutputStream out = new FileOutputStream(part, false)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = src.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                if (p != null && now - last >= REPORT_INTERVAL_MS) {
                    last = now;
                    if (!p.onProgress(done, entry.sizeBytes)) throw new PausedException();
                }
            }
        } catch (Exception e) {
            part.delete();
            throw e;
        }
        if (done != entry.sizeBytes || !sha256Of(part).equalsIgnoreCase(entry.sha256)) {
            part.delete();
            throw new VerifyException();
        }
        if (!part.renameTo(file())) throw new IOException("无法重命名模型文件");
        if (p != null) p.onProgress(entry.sizeBytes, entry.sizeBytes);
    }

    void delete() {
        file().delete();
        part().delete();
    }

    static String sha256Of(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder(64);
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static long totalFrom(String contentRange) {
        if (contentRange == null) return -1;
        int slash = contentRange.lastIndexOf('/');
        if (slash < 0) return -1;
        try {
            return Long.parseLong(contentRange.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
