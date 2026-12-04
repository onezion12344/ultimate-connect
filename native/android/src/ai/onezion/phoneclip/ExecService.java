package ai.onezion.phoneclip;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * UserService body. Shizuku starts this class inside a separate process that
 * runs with the shell identity (uid 2000 when Shizuku itself was started over
 * adb), so ProcessBuilder here can run the same commands an `adb shell` would.
 *
 * Deliberately plain Java: the UserService process has no application Context
 * and no ContentResolver. It only ever executes an argv array; the allowlist
 * is enforced in the app process (ExecPolicy) before the call gets here.
 */
public final class ExecService extends IExec.Stub {

    private static final int MAX_OUT = 256 * 1024;
    private static final int MAX_ERR = 64 * 1024;

    @Override
    public String exec(String[] argv, int timeoutMs) {
        if (argv == null || argv.length == 0 || argv.length > 32) {
            return json(-1, "", "bad argv");
        }
        for (String a : argv) {
            if (a == null || a.length() > 1024) return json(-1, "", "bad arg");
        }
        int timeout = Math.max(1000, Math.min(timeoutMs, 30000));
        Process p = null;
        try {
            p = new ProcessBuilder(argv).start();
            final Process proc = p;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread tOut = pump(proc.getInputStream(), out, MAX_OUT);
            Thread tErr = pump(proc.getErrorStream(), err, MAX_ERR);

            boolean done = p.waitFor(timeout, TimeUnit.MILLISECONDS);
            if (!done) {
                p.destroyForcibly();
                p.waitFor(2000, TimeUnit.MILLISECONDS);
            }
            tOut.join(500);
            tErr.join(500);
            if (!done) return json(-1, text(out), "timeout");
            return json(p.exitValue(), text(out), text(err));
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return json(-1, "", e.getClass().getSimpleName());
        }
    }

    private static Thread pump(InputStream in, ByteArrayOutputStream sink, int cap) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            int n;
            try {
                while ((n = in.read(buf)) > 0) {
                    synchronized (sink) {
                        int room = cap - sink.size();
                        if (room > 0) sink.write(buf, 0, Math.min(room, n));
                    }
                }
            } catch (IOException ignored) {
            } finally {
                try { in.close(); } catch (IOException ignored) {}
            }
        }, "exec-pump");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static String text(ByteArrayOutputStream b) {
        synchronized (b) {
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String json(int code, String out, String err) {
        StringBuilder sb = new StringBuilder(64 + out.length() + err.length());
        sb.append("{\"code\":").append(code).append(",\"out\":\"");
        escape(sb, out);
        sb.append("\",\"err\":\"");
        escape(sb, err);
        sb.append("\"}");
        return sb.toString();
    }

    private static void escape(StringBuilder sb, String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
    }
}
