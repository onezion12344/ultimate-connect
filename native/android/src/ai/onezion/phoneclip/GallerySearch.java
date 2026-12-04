package ai.onezion.phoneclip;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Offline, non-root photo search over the standard Android MediaStore.
 *
 * <p>This is the first bounded slice of phone-first gallery search: photos
 * only. It queries columns the platform already exposes (display name, title,
 * added/taken dates, MIME type, size, bucket, relative path) through
 * {@link MediaStore.Images}, under the photo permissions the manifest already
 * declares: {@code READ_MEDIA_IMAGES} (or the declared
 * {@code READ_EXTERNAL_STORAGE} below API 33) plus
 * {@code READ_MEDIA_VISUAL_USER_SELECTED} for partial access on API 34+.
 * Video is deliberately excluded because the app does not declare the video
 * read permission, and this slice must not widen media access. No
 * vendor-internal providers are touched, no file bytes are read, and there is
 * no logging or network code.
 *
 * <p>The manifest declaration already exists, but ClipService / MainActivity
 * wiring is still absent from this slice. {@link #search(Context, String,
 * long, long, int)} is the device entry point; it delegates the whole
 * orchestration to {@link #run(Query, Env)}, a pure seam that host tests
 * drive without Android stubs.
 *
 * <p>Query semantics: {@code text} matches {@code _display_name} or
 * {@code title} (case-insensitive ASCII, literal wildcards thanks to
 * {@code ESCAPE}); {@code since}/{@code until} are epoch <em>seconds</em>
 * compared against {@code date_added}, with {@code 0} meaning unbounded and
 * {@code until} inclusive. Results are newest first, capped at
 * {@link #MAX_LIMIT}.
 */
final class GallerySearch {

    static final String ENGINE = "mediastore";
    static final String KIND_IMAGE = "image";

    static final int DEFAULT_LIMIT = 40;
    static final int MAX_LIMIT = 100;
    static final int MAX_TEXT = 200;

    static final String STATE_OK = "ok";
    static final String STATE_SELECTED = "selected";
    static final String STATE_DENIED = "denied";
    static final String STATE_ERROR = "error";

    private static final String[] PROJECTION = {
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.TITLE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
    };

    private static final String SORT = MediaStore.MediaColumns.DATE_ADDED + " DESC, "
            + MediaStore.MediaColumns._ID + " DESC";

    private GallerySearch() {}

    /** Immutable, validated view of one search request. */
    static final class Query {
        final String text;
        final long since;
        final long until;
        final int limit;
        final boolean valid;
        final String reason;

        private Query(String text, long since, long until, int limit,
                      boolean valid, String reason) {
            this.text = text;
            this.since = since;
            this.until = until;
            this.limit = limit;
            this.valid = valid;
            this.reason = reason;
        }

        static Query of(String text, long since, long until, int limit) {
            String t = normalizeText(text);
            long s = Math.max(0, since);
            long u = Math.max(0, until);
            int l = clampLimit(limit);
            if (s > 0 && u > 0 && u < s) {
                return new Query(t, s, u, l, false, "date-range");
            }
            if (t.isEmpty() && s == 0 && u == 0) {
                return new Query(t, s, u, l, false, "query");
            }
            return new Query(t, s, u, l, true, "");
        }
    }

    /** SQL selection and its positional args. Both are null for an invalid query. */
    static final class Selection {
        final String where;
        final String[] args;

        Selection(String where, String[] args) {
            this.where = where;
            this.args = args;
        }
    }

    /** One metadata row. Field values never include file contents or absolute paths. */
    static final class Hit {
        String kind = "";
        long id;
        String name = "";
        String title = "";
        String mime = "";
        long size;
        long dateAdded;
        long dateTaken;
        String bucket = "";
        String path = "";
        String uri = "";
    }

    /** Seam over Cursor so row mapping is testable without the framework. */
    interface Row {
        String text(String column);

        long number(String column);
    }

    /**
     * Everything {@link #run(Query, Env)} needs from the platform. Host tests
     * implement this with synthetic data, so the orchestration that ships is
     * the orchestration under test.
     */
    interface Env {
        int sdk();

        boolean granted(String permission);

        /** Null means the provider answered with a null cursor (allowed, empty). */
        Source openImages(Selection selection) throws Exception;

        String uri(long id);
    }

    /** Bounded row stream over one collection. */
    interface Source extends Closeable {
        boolean next();

        Row row();
    }

    /** Plain result of {@link #run(Query, Env)}; JSON is built separately. */
    static final class Outcome {
        boolean ok;
        boolean available;
        String reason = "";
        List<Hit> hits = new ArrayList<>();
        final List<SourceState> sources = new ArrayList<>();
    }

    static final class SourceState {
        final String kind;
        String state = "";
        int count;
        String error = "";

        SourceState(String kind) {
            this.kind = kind;
        }
    }

    static int clampLimit(int limit) {
        if (limit <= 0) return DEFAULT_LIMIT;
        return Math.min(limit, MAX_LIMIT);
    }

    static String normalizeText(String text) {
        if (text == null) return "";
        String t = text.trim();
        return t.length() > MAX_TEXT ? t.substring(0, MAX_TEXT) : t;
    }

    /**
     * Makes LIKE wildcards in the user's term literal. Backslash is the escape
     * character declared in {@link #selectionFor(Query)}.
     */
    static String escapeLike(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' || ch == '%' || ch == '_') b.append('\\');
            b.append(ch);
        }
        return b.toString();
    }

    static Selection selectionFor(Query q) {
        if (q == null || !q.valid) return new Selection(null, null);
        List<String> clauses = new ArrayList<>(3);
        List<String> args = new ArrayList<>(4);
        if (!q.text.isEmpty()) {
            String pattern = "%" + escapeLike(q.text) + "%";
            clauses.add("(" + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? ESCAPE '\\'"
                    + " OR " + MediaStore.MediaColumns.TITLE + " LIKE ? ESCAPE '\\')");
            args.add(pattern);
            args.add(pattern);
        }
        if (q.since > 0) {
            clauses.add(MediaStore.MediaColumns.DATE_ADDED + " >= ?");
            args.add(Long.toString(q.since));
        }
        if (q.until > 0) {
            clauses.add(MediaStore.MediaColumns.DATE_ADDED + " <= ?");
            args.add(Long.toString(q.until));
        }
        return new Selection(String.join(" AND ", clauses),
                args.toArray(new String[0]));
    }

    static Hit hitFromRow(String kind, Row row) {
        Hit h = new Hit();
        h.kind = kind == null ? "" : kind;
        h.id = row.number(MediaStore.MediaColumns._ID);
        h.name = nz(row.text(MediaStore.MediaColumns.DISPLAY_NAME));
        h.title = nz(row.text(MediaStore.MediaColumns.TITLE));
        h.mime = nz(row.text(MediaStore.MediaColumns.MIME_TYPE));
        h.size = row.number(MediaStore.MediaColumns.SIZE);
        h.dateAdded = row.number(MediaStore.MediaColumns.DATE_ADDED);
        h.dateTaken = row.number(MediaStore.MediaColumns.DATE_TAKEN);
        h.bucket = nz(row.text(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME));
        h.path = nz(row.text(MediaStore.MediaColumns.RELATIVE_PATH));
        return h;
    }

    /** Newest first, ties broken by row id, then kind; returns a trimmed copy. */
    static List<Hit> newestFirst(List<Hit> hits, int limit) {
        List<Hit> copy = new ArrayList<>(hits);
        Collections.sort(copy, new Comparator<Hit>() {
            @Override public int compare(Hit a, Hit b) {
                if (a.dateAdded != b.dateAdded) return Long.compare(b.dateAdded, a.dateAdded);
                if (a.id != b.id) return Long.compare(b.id, a.id);
                return a.kind.compareTo(b.kind);
            }
        });
        if (copy.size() > limit) return new ArrayList<>(copy.subList(0, limit));
        return copy;
    }

    /** Photo permission for this API level. */
    static String requiredPermission(int sdk) {
        return sdk >= 33
                ? Manifest.permission.READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    /**
     * Maps permission bits to a source state. From API 34 a user may grant
     * only selected photos instead of the whole library.
     */
    static String permissionState(boolean granted, boolean selected, int sdk) {
        if (granted) return STATE_OK;
        if (sdk >= 34 && selected) return STATE_SELECTED;
        return STATE_DENIED;
    }

    /**
     * The one orchestration used on device and in host tests. Never falls back
     * to another source: a denied permission or a failed provider returns an
     * unavailable outcome with a reason.
     */
    static Outcome run(Query q, Env env) {
        Outcome o = new Outcome();
        o.ok = q != null && q.valid;
        if (q == null || !q.valid) {
            o.reason = q == null ? "query" : q.reason;
            return o;
        }

        int sdk = env.sdk();
        String state = permissionState(
                env.granted(requiredPermission(sdk)),
                sdk >= 34 && env.granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED),
                sdk);
        SourceState source = new SourceState(KIND_IMAGE);
        o.sources.add(source);
        if (STATE_DENIED.equals(state)) {
            source.state = STATE_DENIED;
            o.reason = "permission";
            return o;
        }

        Selection sel = selectionFor(q);
        try (Source rows = env.openImages(sel)) {
            List<Hit> all = new ArrayList<>();
            int n = 0;
            if (rows != null) {
                while (n < q.limit && rows.next()) {
                    Hit h = hitFromRow(KIND_IMAGE, rows.row());
                    h.uri = env.uri(h.id);
                    all.add(h);
                    n++;
                }
            }
            source.state = state;
            source.count = n;
            o.hits = newestFirst(all, q.limit);
            o.available = true;
            return o;
        } catch (SecurityException e) {
            source.state = STATE_DENIED;
            o.reason = "permission";
            return o;
        } catch (Throwable t) {
            source.state = STATE_ERROR;
            source.error = t.getClass().getSimpleName();
            o.reason = "error";
            return o;
        }
    }

    /**
     * Device entry point. Runs the same {@link #run(Query, Env)} orchestration
     * as the host tests, then serializes the plain outcome to JSON.
     */
    static JSONObject search(Context ctx, String text, long since, long until, int limit) {
        Query q = Query.of(text, since, until, limit);
        Outcome outcome;
        try {
            outcome = run(q, new AndroidEnv(ctx));
        } catch (Throwable t) {
            outcome = new Outcome();
            outcome.ok = false;
            outcome.reason = t.getClass().getSimpleName();
        }
        return toJson(q, outcome);
    }

    private static JSONObject toJson(Query q, Outcome o) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", o.ok);
            out.put("engine", ENGINE);
            out.put("query", q.text);
            out.put("since", q.since);
            out.put("until", q.until);
            out.put("limit", q.limit);
            out.put("available", o.available);
            if (!o.reason.isEmpty()) out.put("reason", o.reason);
            JSONArray hits = new JSONArray();
            for (Hit h : o.hits) hits.put(hitJson(h));
            out.put("hits", hits);
            out.put("count", hits.length());
            JSONArray sources = new JSONArray();
            for (SourceState s : o.sources) sources.put(sourceJson(s));
            out.put("sources", sources);
        } catch (Exception e) {
            // org.json does not fail for the value types used here; stay total.
            try {
                JSONObject fallback = new JSONObject();
                fallback.put("ok", false);
                fallback.put("engine", ENGINE);
                fallback.put("available", false);
                fallback.put("reason", e.getClass().getSimpleName());
                fallback.put("hits", new JSONArray());
                fallback.put("count", 0);
                fallback.put("sources", new JSONArray());
                return fallback;
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static JSONObject hitJson(Hit h) throws Exception {
        JSONObject o = new JSONObject();
        o.put("kind", h.kind);
        o.put("id", h.id);
        o.put("name", h.name);
        o.put("title", h.title);
        o.put("mime", h.mime);
        o.put("size", h.size);
        o.put("date_added", h.dateAdded);
        o.put("date_taken", h.dateTaken);
        o.put("bucket", h.bucket);
        o.put("path", h.path);
        o.put("uri", h.uri);
        return o;
    }

    private static JSONObject sourceJson(SourceState s) throws Exception {
        JSONObject o = new JSONObject();
        o.put("kind", s.kind);
        o.put("state", s.state);
        o.put("count", s.count);
        if (s.error != null && !s.error.isEmpty()) o.put("error", s.error);
        return o;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static Uri imagesUri() {
        return MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL);
    }

    /** Device implementation of the seam. Contains no policy of its own. */
    private static final class AndroidEnv implements Env {
        private final Context ctx;

        AndroidEnv(Context ctx) {
            this.ctx = ctx;
        }

        @Override public int sdk() {
            return Build.VERSION.SDK_INT;
        }

        @Override public boolean granted(String permission) {
            return ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        }

        @Override public Source openImages(Selection sel) {
            Uri base = imagesUri();
            Cursor c = ctx.getContentResolver().query(
                    base, PROJECTION, sel.where, sel.args, SORT);
            if (c == null) return null;
            return new CursorSource(c);
        }

        @Override public String uri(long id) {
            return Uri.withAppendedPath(imagesUri(), Long.toString(id)).toString();
        }
    }

    private static final class CursorSource implements Source {
        private final Cursor c;
        private final Row row;

        CursorSource(Cursor c) {
            this.c = c;
            this.row = new CursorRow(c);
        }

        @Override public boolean next() {
            return c.moveToNext();
        }

        @Override public Row row() {
            return row;
        }

        @Override public void close() {
            c.close();
        }
    }

    private static final class CursorRow implements Row {
        private final Cursor c;

        CursorRow(Cursor c) {
            this.c = c;
        }

        @Override public String text(String column) {
            int i = c.getColumnIndex(column);
            return i < 0 || c.isNull(i) ? "" : c.getString(i);
        }

        @Override public long number(String column) {
            int i = c.getColumnIndex(column);
            return i < 0 || c.isNull(i) ? 0L : c.getLong(i);
        }
    }
}
