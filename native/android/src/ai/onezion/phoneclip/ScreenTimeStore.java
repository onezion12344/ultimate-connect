package ai.onezion.phoneclip;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/** Local-only store for the screen-time plugin. One SQLite file under filesDir. */
final class ScreenTimeStore extends SQLiteOpenHelper {
    private static final String NAME = "screentime.db";
    private static final int VERSION = 1;

    static final class Frame {
        long id;
        long ts;
        String pkg = "";
        String title = "";
        String path = "";
        String ocr = "";
        long hash;
    }

    ScreenTimeStore(Context c) {
        super(c.getApplicationContext(), NAME, null, VERSION);
        setWriteAheadLoggingEnabled(true);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE events ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "ts INTEGER NOT NULL,"
                + "kind TEXT NOT NULL,"
                + "pkg TEXT NOT NULL DEFAULT '',"
                + "title TEXT NOT NULL DEFAULT '',"
                + "text TEXT NOT NULL DEFAULT '')");
        db.execSQL("CREATE INDEX events_ts ON events(ts)");
        db.execSQL("CREATE INDEX events_pkg_ts ON events(pkg, ts)");
        db.execSQL("CREATE TABLE frames ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "ts INTEGER NOT NULL,"
                + "pkg TEXT NOT NULL DEFAULT '',"
                + "title TEXT NOT NULL DEFAULT '',"
                + "path TEXT NOT NULL DEFAULT '',"
                + "ocr TEXT NOT NULL DEFAULT '',"
                + "hash INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX frames_ts ON frames(ts)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // v1 only; keep user history if a later version needs a migration.
    }

    void addEvent(ScreenTimeLogic.Ev e) {
        ContentValues v = new ContentValues();
        v.put("ts", e.ts);
        v.put("kind", e.kind);
        v.put("pkg", e.pkg);
        v.put("title", e.title);
        v.put("text", e.text);
        getWritableDatabase().insert("events", null, v);
    }

    void addFrame(long ts, String pkg, String title, String path, String ocr, long hash) {
        ContentValues v = new ContentValues();
        v.put("ts", ts);
        v.put("pkg", pkg == null ? "" : pkg);
        v.put("title", title == null ? "" : title);
        v.put("path", path == null ? "" : path);
        v.put("ocr", ocr == null ? "" : ocr);
        v.put("hash", hash);
        getWritableDatabase().insert("frames", null, v);
    }

    List<ScreenTimeLogic.Ev> events(long from, long to) {
        ArrayList<ScreenTimeLogic.Ev> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("events",
                new String[] {"ts", "kind", "pkg", "title", "text"},
                "ts >= ? AND ts <= ?", new String[] {String.valueOf(from), String.valueOf(to)},
                null, null, "ts ASC")) {
            while (c.moveToNext()) {
                out.add(new ScreenTimeLogic.Ev(c.getLong(0), c.getString(1),
                        c.getString(2), c.getString(3), c.getString(4)));
            }
        }
        return out;
    }

    List<Frame> frames(long from, long to) {
        ArrayList<Frame> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("frames",
                new String[] {"id", "ts", "pkg", "title", "path", "ocr", "hash"},
                "ts >= ? AND ts <= ?", new String[] {String.valueOf(from), String.valueOf(to)},
                null, null, "ts ASC")) {
            while (c.moveToNext()) {
                Frame f = new Frame();
                f.id = c.getLong(0);
                f.ts = c.getLong(1);
                f.pkg = c.getString(2);
                f.title = c.getString(3);
                f.path = c.getString(4);
                f.ocr = c.getString(5);
                f.hash = c.getLong(6);
                out.add(f);
            }
        }
        return out;
    }

    /** Metadata only: prune must not load OCR text into memory. */
    List<Frame> framesForPrune(long to) {
        ArrayList<Frame> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("frames",
                new String[] {"id", "ts", "path"},
                "ts <= ?", new String[] {String.valueOf(to)},
                null, null, "ts ASC")) {
            while (c.moveToNext()) {
                Frame f = new Frame();
                f.id = c.getLong(0);
                f.ts = c.getLong(1);
                f.path = c.getString(2);
                out.add(f);
            }
        }
        return out;
    }

    void deleteFrame(long id) {
        getWritableDatabase().delete("frames", "id = ?",
                new String[] {String.valueOf(id)});
    }

    /** Text search across events and frame OCR, newest first. */
    List<ScreenTimeLogic.Ev> search(String query, long from, long to, int limit) {
        ArrayList<ScreenTimeLogic.Ev> out = new ArrayList<>();
        if (query == null || query.trim().isEmpty()) return out;
        String like = "%" + query.trim() + "%";
        int cap = Math.max(1, Math.min(limit, 500));
        try (Cursor c = getReadableDatabase().query("events",
                new String[] {"ts", "kind", "pkg", "title", "text"},
                "ts >= ? AND ts <= ? AND (text LIKE ? OR title LIKE ? OR pkg LIKE ?)",
                new String[] {String.valueOf(from), String.valueOf(to), like, like, like},
                null, null, "ts DESC", String.valueOf(cap))) {
            while (c.moveToNext()) {
                out.add(new ScreenTimeLogic.Ev(c.getLong(0), c.getString(1),
                        c.getString(2), c.getString(3), c.getString(4)));
            }
        }
        try (Cursor c = getReadableDatabase().query("frames",
                new String[] {"ts", "pkg", "title", "ocr"},
                "ts >= ? AND ts <= ? AND (ocr LIKE ? OR title LIKE ?)",
                new String[] {String.valueOf(from), String.valueOf(to), like, like},
                null, null, "ts DESC", String.valueOf(cap))) {
            while (c.moveToNext()) {
                out.add(new ScreenTimeLogic.Ev(c.getLong(0), "frame", c.getString(1),
                        c.getString(2), c.getString(3)));
            }
        }
        out.sort((a, b) -> Long.compare(b.ts, a.ts));
        if (out.size() > cap) return new ArrayList<>(out.subList(0, cap));
        return out;
    }

    int count(String table, long from, long to) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM " + table + " WHERE ts >= ? AND ts <= ?",
                new String[] {String.valueOf(from), String.valueOf(to)})) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    void prune(long eventsBefore, long framesBefore) {
        SQLiteDatabase db = getWritableDatabase();
        db.delete("events", "ts < ?", new String[] {String.valueOf(eventsBefore)});
        db.delete("frames", "ts < ?", new String[] {String.valueOf(framesBefore)});
    }

    /** Window text is the bulky part; it does not need the 30-day event life. */
    void pruneText(long before) {
        getWritableDatabase().delete("events", "kind = 'text' AND ts < ?",
                new String[] {String.valueOf(before)});
    }

    /**
     * Explicit user-triggered deletion. Best-effort durable cleanup: secure
     * delete where SQLite supports it, a WAL checkpoint/truncate, then VACUUM.
     * Returns true only when both tables verify empty. This is not a forensic
     * erasure guarantee.
     */
    boolean clearDurable() {
        SQLiteDatabase db = getWritableDatabase();
        try {
            db.execSQL("PRAGMA secure_delete = ON");
        } catch (Throwable ignored) {}
        try {
            db.beginTransaction();
            try {
                db.delete("events", null, null);
                db.delete("frames", null, null);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Throwable t) {
            return false;
        }
        try (Cursor c = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null)) {
            if (c != null) c.moveToFirst();
        } catch (Throwable ignored) {}
        try {
            db.execSQL("VACUUM");
        } catch (Throwable ignored) {}
        try (Cursor c = db.rawQuery(
                "SELECT (SELECT COUNT(*) FROM events) + (SELECT COUNT(*) FROM frames)",
                null)) {
            return c.moveToFirst() && c.getInt(0) == 0;
        } catch (Throwable t) {
            return false;
        }
    }
}
