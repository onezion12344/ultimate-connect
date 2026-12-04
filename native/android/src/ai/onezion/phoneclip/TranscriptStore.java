package ai.onezion.phoneclip;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Checkpoint store for transcription jobs:
 * filesDir/transcripts/&lt;jobId&gt;.json.
 *
 * The record carries the endpoint host only — never the key or the full URL —
 * and is rewritten after every segment so a killed process still leaves a
 * readable partial result.
 */
final class TranscriptStore {
    private TranscriptStore() {}

    static final class Record {
        String id = "";
        String displayName = "";
        String sourceUri = "";
        String mime = "";
        long createdAt;
        long durationMs;
        String status = "running";
        String mode = TranscribeRequest.MODE_TRANSCRIPTIONS;
        String model = "";
        String endpointHost = "";
        final List<TranscriptFormat.Segment> segments = new ArrayList<>();
    }

    static File dir(Context c) {
        return new File(c.getFilesDir(), "transcripts");
    }

    static File fileFor(Context c, String id) {
        return new File(dir(c), safeName(id) + ".json");
    }

    static synchronized void save(Context c, Record r) throws Exception {
        File dir = dir(c);
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建转写目录");
        JSONObject o = new JSONObject();
        o.put("id", r.id);
        o.put("displayName", r.displayName);
        o.put("sourceUri", r.sourceUri);
        o.put("mime", r.mime);
        o.put("createdAt", r.createdAt);
        o.put("durationMs", r.durationMs);
        o.put("status", r.status);
        o.put("mode", r.mode);
        o.put("model", r.model);
        o.put("endpointHost", r.endpointHost);
        JSONArray segments = new JSONArray();
        for (TranscriptFormat.Segment s : r.segments) {
            JSONObject seg = new JSONObject();
            seg.put("i", s.i);
            seg.put("startMs", s.startMs);
            seg.put("endMs", s.endMs);
            seg.put("status", s.status);
            if (s.text != null) seg.put("text", s.text);
            JSONArray subs = new JSONArray();
            for (TranscriptFormat.Sub sub : s.subs) {
                JSONObject item = new JSONObject();
                item.put("startMs", sub.startMs);
                item.put("endMs", sub.endMs);
                item.put("text", sub.text);
                subs.put(item);
            }
            seg.put("subs", subs);
            segments.put(seg);
        }
        o.put("segments", segments);

        File target = fileFor(c, r.id);
        File tmp = new File(dir, safeName(r.id) + ".json.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(o.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            if (!tmp.renameTo(target)) throw new Exception("无法写入转写记录");
        }
    }

    static Record load(Context c, String id) {
        return load(fileFor(c, id));
    }

    /**
     * Newest {@code limit} records by file mtime (checkpoints are rewritten as
     * segments land). File metadata is read for every entry, but only the
     * selected records are parsed, so a large history stays cheap. Callers must
     * still run this off the main thread.
     */
    static List<Record> recent(Context c, int limit) {
        List<Record> out = new ArrayList<>();
        File[] files = dir(c).listFiles();
        if (files == null) return out;
        List<File> json = new ArrayList<>();
        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(".json")) json.add(f);
        }
        Collections.sort(json, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        int max = Math.min(Math.max(0, limit), json.size());
        for (int i = 0; i < max; i++) {
            Record r = load(json.get(i));
            if (r != null) out.add(r);
        }
        return out;
    }

    private static Record load(File f) {
        if (!f.isFile()) return null;
        try (InputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            JSONObject o = new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
            Record r = new Record();
            r.id = o.optString("id", "");
            r.displayName = o.optString("displayName", "");
            r.sourceUri = o.optString("sourceUri", "");
            r.mime = o.optString("mime", "");
            r.createdAt = o.optLong("createdAt", 0);
            r.durationMs = o.optLong("durationMs", 0);
            r.status = o.optString("status", "failed");
            r.mode = o.optString("mode", TranscribeRequest.MODE_TRANSCRIPTIONS);
            r.model = o.optString("model", "");
            r.endpointHost = o.optString("endpointHost", "");
            JSONArray segments = o.optJSONArray("segments");
            if (segments != null) {
                for (int i = 0; i < segments.length(); i++) {
                    JSONObject seg = segments.optJSONObject(i);
                    if (seg == null) continue;
                    List<TranscriptFormat.Sub> subs = new ArrayList<>();
                    JSONArray rawSubs = seg.optJSONArray("subs");
                    if (rawSubs != null) {
                        for (int k = 0; k < rawSubs.length(); k++) {
                            JSONObject item = rawSubs.optJSONObject(k);
                            if (item == null) continue;
                            subs.add(new TranscriptFormat.Sub(
                                    item.optLong("startMs", 0),
                                    item.optLong("endMs", 0),
                                    item.optString("text", "")));
                        }
                    }
                    r.segments.add(new TranscriptFormat.Segment(
                            seg.optInt("i", i),
                            seg.optLong("startMs", 0),
                            seg.optLong("endMs", 0),
                            seg.optString("status", "pending"),
                            seg.has("text") && !seg.isNull("text")
                                    ? seg.optString("text", "") : null,
                            subs));
                }
            }
            if (r.id.isEmpty()) r.id = f.getName().replaceFirst("\\.json$", "");
            return r;
        } catch (Exception e) {
            return null;
        }
    }

    /** Job ids are generated alnum; keep a hostile id from escaping the folder. */
    private static String safeName(String id) {
        return id == null ? "unknown" : id.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
