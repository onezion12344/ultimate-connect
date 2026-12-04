#!/bin/bash
# Host tests for GallerySearch: query validation, LIKE escaping, MediaStore
# selection building, row mapping, merge/sort, permission rules, and the full
# run() orchestration through a synthetic Env seam. No device, no Gradle, no
# media: synthetic rows and strings only.
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
JAR=$(ls /opt/homebrew/share/android-commandlinetools/platforms/android-*/android.jar 2>/dev/null | tail -1)
[ -n "$JAR" ] || { echo "android.jar not found"; exit 1; }

SRC="$ROOT/src/ai/onezion/phoneclip/GallerySearch.java"
[ -f "$SRC" ] || { echo "FAIL  GallerySearch.java is missing"; exit 1; }

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
mkdir -p "$T/ai/onezion/phoneclip"
cat > "$T/ai/onezion/phoneclip/GallerySearchTest.java" <<'JAVA'
package ai.onezion.phoneclip;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class GallerySearchTest {
    static int pass, fail;

    static void check(String n, boolean c) {
        (c ? System.out : System.err).println((c ? "PASS  " : "FAIL  ") + n);
        if (c) pass++; else fail++;
    }

    static void eq(String n, Object want, Object got) {
        boolean ok = want == null ? got == null : want.equals(got);
        check(n + (ok ? "" : " (want=" + want + " got=" + got + ")"), ok);
    }

    static String repeat(char ch, int n) {
        StringBuilder b = new StringBuilder(n);
        for (int i = 0; i < n; i++) b.append(ch);
        return b.toString();
    }

    static GallerySearch.Hit hit(String kind, long id, long dateAdded) {
        GallerySearch.Hit h = new GallerySearch.Hit();
        h.kind = kind;
        h.id = id;
        h.dateAdded = dateAdded;
        return h;
    }

    /** Synthetic row: no Cursor, no MediaStore, no device. */
    static final class FakeRow implements GallerySearch.Row {
        final Map<String, String> values = new HashMap<>();

        FakeRow put(String column, String value) {
            values.put(column, value);
            return this;
        }

        @Override public String text(String column) {
            return values.get(column);
        }

        @Override public long number(String column) {
            String v = values.get(column);
            return v == null || v.isEmpty() ? 0L : Long.parseLong(v);
        }
    }

    static GallerySearch.Row row(long id, String name, long dateAdded) {
        return new FakeRow()
                .put("_id", Long.toString(id))
                .put("_display_name", name)
                .put("date_added", Long.toString(dateAdded));
    }

    static final class FakeSource implements GallerySearch.Source {
        final List<GallerySearch.Row> rows = new ArrayList<>();
        int cursor = -1;
        boolean closed;

        FakeSource add(GallerySearch.Row r) {
            rows.add(r);
            return this;
        }

        @Override public boolean next() {
            return ++cursor < rows.size();
        }

        @Override public GallerySearch.Row row() {
            return rows.get(cursor);
        }

        @Override public void close() {
            closed = true;
        }
    }

    /** Synthetic platform: drives the same run() orchestration used on device. */
    static final class FakeEnv implements GallerySearch.Env {
        int sdk = 36;
        boolean imagesGranted = true;
        boolean selectedGranted = false;
        FakeSource source = new FakeSource();
        RuntimeException openError;
        boolean opened;
        GallerySearch.Selection selection;

        @Override public int sdk() {
            return sdk;
        }

        @Override public boolean granted(String permission) {
            if ("android.permission.READ_MEDIA_IMAGES".equals(permission)) return imagesGranted;
            if ("android.permission.READ_MEDIA_VISUAL_USER_SELECTED".equals(permission)) {
                return selectedGranted;
            }
            if ("android.permission.READ_EXTERNAL_STORAGE".equals(permission)) return imagesGranted;
            return false;
        }

        @Override public GallerySearch.Source openImages(GallerySearch.Selection sel) {
            opened = true;
            selection = sel;
            if (openError != null) throw openError;
            return source;
        }

        @Override public String uri(long id) {
            return "fake://image/" + id;
        }
    }

    public static void main(String[] a) {
        // ---- Query validation, trimming, bounds ----
        GallerySearch.Query idle = GallerySearch.Query.of(null, 0, 0, 0);
        check("empty query is invalid", !idle.valid);
        eq("empty query reason", "query", idle.reason);
        eq("default limit", 40, idle.limit);
        check("whitespace-only query is invalid",
                !GallerySearch.Query.of("   ", 0, 0, 10).valid);
        check("text query is valid", GallerySearch.Query.of("cat", 0, 0, 10).valid);
        GallerySearch.Query text = GallerySearch.Query.of("  cat  ", 0, 0, -1);
        eq("text is trimmed", "cat", text.text);
        eq("negative limit becomes default", 40, text.limit);
        eq("limit above max clamps", 100,
                GallerySearch.Query.of("cat", 0, 0, 101).limit);
        eq("limit at max is kept", 100,
                GallerySearch.Query.of("cat", 0, 0, 100).limit);
        eq("limit of one is kept", 1,
                GallerySearch.Query.of("cat", 0, 0, 1).limit);
        check("date-only query is valid",
                GallerySearch.Query.of(null, 100, 0, 5).valid);
        GallerySearch.Query bad = GallerySearch.Query.of("cat", 200, 100, 5);
        check("inverted date range is invalid", !bad.valid);
        eq("inverted date range reason", "date-range", bad.reason);
        check("negative bounds are unbounded (empty query stays invalid)",
                !GallerySearch.Query.of(null, -5, -9, 0).valid);
        GallerySearch.Query longText =
                GallerySearch.Query.of(repeat('x', 250), 0, 0, 5);
        eq("query text capped at 200 chars", 200, longText.text.length());

        // ---- LIKE escaping: user input must be literal ----
        eq("percent is escaped", "100\\%", GallerySearch.escapeLike("100%"));
        eq("underscore is escaped", "a\\_b", GallerySearch.escapeLike("a_b"));
        eq("backslash is escaped", "a\\\\b", GallerySearch.escapeLike("a\\b"));
        eq("plain name unchanged", "cat.jpg", GallerySearch.escapeLike("cat.jpg"));
        eq("CJK unchanged", "海边", GallerySearch.escapeLike("海边"));

        // ---- Selection building ----
        GallerySearch.Selection ts = GallerySearch.selectionFor(
                GallerySearch.Query.of("100%", 0, 0, 40));
        check("text selection matches display name",
                ts.where.contains("_display_name"));
        check("text selection matches title", ts.where.contains("title"));
        check("text selection uses ESCAPE", ts.where.contains("ESCAPE"));
        eq("text selection has two args", 2, ts.args.length);
        eq("text pattern is escaped", "%100\\%%", ts.args[0]);
        eq("pattern is repeated for title", ts.args[0], ts.args[1]);
        check("text-only selection has no date clause",
                !ts.where.contains("date_added"));

        GallerySearch.Selection ds = GallerySearch.selectionFor(
                GallerySearch.Query.of("", 1000, 2000, 10));
        check("date selection has lower bound", ds.where.contains("date_added >= ?"));
        check("date selection has inclusive upper bound",
                ds.where.contains("date_added <= ?"));
        eq("date selection has two args", 2, ds.args.length);
        eq("since arg", "1000", ds.args[0]);
        eq("until arg", "2000", ds.args[1]);
        check("date-only selection has no LIKE", !ds.where.contains("LIKE"));

        GallerySearch.Selection both = GallerySearch.selectionFor(
                GallerySearch.Query.of("cat", 1000, 0, 10));
        check("combined selection joins clauses with AND",
                both.where.contains(" AND "));
        eq("combined args length", 3, both.args.length);
        eq("combined last arg is since", "1000", both.args[2]);

        GallerySearch.Selection invalid = GallerySearch.selectionFor(
                GallerySearch.Query.of(null, 0, 0, 0));
        check("invalid query builds no selection",
                invalid.where == null && invalid.args == null);

        // ---- Row mapping (synthetic values only) ----
        FakeRow r = new FakeRow()
                .put("_id", "42")
                .put("_display_name", "beach.jpg")
                .put("title", "Beach")
                .put("mime_type", "image/jpeg")
                .put("_size", "12345")
                .put("date_added", "1700000000")
                .put("datetaken", "1699999000000")
                .put("bucket_display_name", "Camera")
                .put("relative_path", "DCIM/Camera/");
        GallerySearch.Hit h = GallerySearch.hitFromRow("image", r);
        eq("hit kind", "image", h.kind);
        eq("hit id", 42L, h.id);
        eq("hit name", "beach.jpg", h.name);
        eq("hit title", "Beach", h.title);
        eq("hit mime", "image/jpeg", h.mime);
        eq("hit size", 12345L, h.size);
        eq("hit date_added", 1700000000L, h.dateAdded);
        eq("hit datetaken", 1699999000000L, h.dateTaken);
        eq("hit bucket", "Camera", h.bucket);
        eq("hit relative path", "DCIM/Camera/", h.path);

        FakeRow emptyRow = new FakeRow();
        GallerySearch.Hit empty = GallerySearch.hitFromRow("image", emptyRow);
        eq("missing id maps to zero", 0L, empty.id);
        eq("missing text maps to empty", "", empty.name);
        eq("null kind maps to empty", "",
                GallerySearch.hitFromRow(null, emptyRow).kind);

        // ---- Merge, sort, trim ----
        List<GallerySearch.Hit> in = new ArrayList<>();
        in.add(hit("image", 1, 100));
        in.add(hit("image", 2, 300));
        in.add(hit("image", 3, 300));
        in.add(hit("image", 4, 200));
        List<GallerySearch.Hit> page = GallerySearch.newestFirst(in, 3);
        eq("merged page is trimmed to limit", 3, page.size());
        eq("newest second wins on id", 3L, page.get(0).id);
        eq("second newest", 2L, page.get(1).id);
        eq("third newest", 4L, page.get(2).id);
        eq("input list is not mutated", 4, in.size());

        // ---- Permission rules ----
        eq("full grant is ok", "ok",
                GallerySearch.permissionState(true, false, 36));
        eq("partial visual grant is selected", "selected",
                GallerySearch.permissionState(false, true, 34));
        eq("selected grant before API 34 is denied", "denied",
                GallerySearch.permissionState(false, true, 33));
        eq("no grant is denied", "denied",
                GallerySearch.permissionState(false, false, 36));
        eq("pre-33 storage grant is ok", "ok",
                GallerySearch.permissionState(true, false, 29));
        eq("image permission on 33+", "android.permission.READ_MEDIA_IMAGES",
                GallerySearch.requiredPermission(33));
        eq("storage permission below 33", "android.permission.READ_EXTERNAL_STORAGE",
                GallerySearch.requiredPermission(32));

        // ---- run(): the exact orchestration the device entry point uses ----
        FakeEnv env = new FakeEnv();
        env.source.add(row(1, "old.jpg", 100)).add(row(2, "new.jpg", 300));
        GallerySearch.Outcome out = GallerySearch.run(
                GallerySearch.Query.of("jpg", 0, 0, 40), env);
        check("run: full grant is ok and available", out.ok && out.available);
        eq("run: success reason is empty", "", out.reason);
        eq("run: one photo source", 1, out.sources.size());
        eq("run: source kind is image", "image", out.sources.get(0).kind);
        eq("run: source state ok", "ok", out.sources.get(0).state);
        eq("run: source count", 2, out.sources.get(0).count);
        eq("run: newest first", 2L, out.hits.get(0).id);
        eq("run: uri comes from env", "fake://image/2", out.hits.get(0).uri);
        check("run: source closed", env.source.closed);
        check("run: selection passed to resolver", env.selection != null
                && env.selection.where.contains("_display_name"));

        FakeEnv selected = new FakeEnv();
        selected.sdk = 34;
        selected.imagesGranted = false;
        selected.selectedGranted = true;
        selected.source.add(row(7, "pick.jpg", 10));
        GallerySearch.Outcome sel = GallerySearch.run(
                GallerySearch.Query.of("pick", 0, 0, 40), selected);
        eq("run: selected grant state", "selected", sel.sources.get(0).state);
        check("run: selected grant still searches",
                sel.available && sel.hits.size() == 1);

        FakeEnv pre34 = new FakeEnv();
        pre34.sdk = 33;
        pre34.imagesGranted = false;
        pre34.selectedGranted = true;
        GallerySearch.Outcome pre = GallerySearch.run(
                GallerySearch.Query.of("x", 0, 0, 40), pre34);
        eq("run: selected grant before 34 is denied", "denied",
                pre.sources.get(0).state);
        check("run: pre-34 selected never opens the provider", !pre34.opened);

        FakeEnv denied = new FakeEnv();
        denied.imagesGranted = false;
        denied.selectedGranted = false;
        GallerySearch.Outcome den = GallerySearch.run(
                GallerySearch.Query.of("x", 0, 0, 40), denied);
        check("run: denied is unavailable", !den.available);
        eq("run: denied reason", "permission", den.reason);
        eq("run: denied source state", "denied", den.sources.get(0).state);
        check("run: denied never opens the provider", !denied.opened);
        eq("run: denied has no hits", 0, den.hits.size());

        // MediaStore answers in SORT order (DATE_ADDED DESC); the fake stream
        // must do the same or truncation would look wrong for the wrong reason.
        FakeEnv many = new FakeEnv();
        many.source.add(row(5, "e", 500)).add(row(4, "d", 400))
                .add(row(3, "c", 300)).add(row(2, "b", 200))
                .add(row(1, "a", 100));
        GallerySearch.Outcome cut = GallerySearch.run(
                GallerySearch.Query.of("", 1, 0, 3), many);
        eq("run: page trimmed to limit", 3, cut.hits.size());
        eq("run: newest kept", 5L, cut.hits.get(0).id);
        eq("run: source count is rows read", 3, cut.sources.get(0).count);
        check("run: source closed after truncation", many.source.closed);

        FakeEnv blocked = new FakeEnv();
        blocked.openError = new SecurityException("refused");
        GallerySearch.Outcome blockedOut = GallerySearch.run(
                GallerySearch.Query.of("x", 0, 0, 40), blocked);
        check("run: provider SecurityException is unavailable", !blockedOut.available);
        eq("run: provider SecurityException reason", "permission", blockedOut.reason);
        eq("run: provider SecurityException state", "denied",
                blockedOut.sources.get(0).state);

        FakeEnv broken = new FakeEnv();
        broken.openError = new IllegalStateException("boom");
        GallerySearch.Outcome brokenOut = GallerySearch.run(
                GallerySearch.Query.of("x", 0, 0, 40), broken);
        eq("run: provider error state", "error", brokenOut.sources.get(0).state);
        eq("run: provider error class", "IllegalStateException",
                brokenOut.sources.get(0).error);
        eq("run: provider error reason", "error", brokenOut.reason);
        check("run: provider error is unavailable", !brokenOut.available);

        FakeEnv invalidEnv = new FakeEnv();
        GallerySearch.Outcome invalidOut = GallerySearch.run(
                GallerySearch.Query.of(null, 0, 0, 0), invalidEnv);
        check("run: invalid query is not ok or available",
                !invalidOut.ok && !invalidOut.available);
        eq("run: invalid query reason", "query", invalidOut.reason);
        check("run: invalid query never opens the provider", !invalidEnv.opened);

        FakeEnv nullCursor = new FakeEnv();
        nullCursor.source = null;
        GallerySearch.Outcome nullOut = GallerySearch.run(
                GallerySearch.Query.of("cat", 0, 0, 40), nullCursor);
        check("run: null cursor is allowed but empty",
                nullOut.available && nullOut.hits.isEmpty());
        eq("run: null cursor source state", "ok", nullOut.sources.get(0).state);

        System.out.println("RESULT: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
JAVA

javac --release 17 -cp "$JAR" -d "$T" \
  "$SRC" "$T/ai/onezion/phoneclip/GallerySearchTest.java" || {
  echo "RESULT: compile failed"; exit 1;
}
java -cp "$JAR:$T" ai.onezion.phoneclip.GallerySearchTest
JAVA_RC=$?

# Static guards for the slice contract: offline, no logging, no side effects,
# photos only (no video collection or video permission), standard MediaStore
# only (no ColorOS-internal provider names).
GUARD_FAIL=0
guard_absent() {
  local name="$1" pat="$2"
  if grep -q -- "$pat" "$SRC"; then
    echo "FAIL  guard: $name must not appear"
    GUARD_FAIL=$((GUARD_FAIL + 1))
  else
    echo "PASS  guard: no $name"
  fi
}
guard_absent "network imports" "java\\.net"
guard_absent "HTTP client" "HttpURLConnection"
guard_absent "Android logging" "android\\.util\\.Log"
guard_absent "process execution" "ProcessBuilder"
guard_absent "runtime exec" "Runtime\\.getRuntime"
guard_absent "stream reads" "openInputStream"
guard_absent "stream writes" "openOutputStream"
guard_absent "video collection" "MediaStore\\.Video"
guard_absent "video permission" "READ_MEDIA_VIDEO"
guard_absent "ColorOS gallery provider" "com\\.oppo"
guard_absent "OPlus gallery provider" "com\\.oplus"
guard_absent "gallery3d provider" "gallery3d"
guard_absent "smart gallery provider" "smart\\.provider"

if [ "$JAVA_RC" -ne 0 ] || [ "$GUARD_FAIL" -ne 0 ]; then
  echo "TEST RESULT: FAILED (guards failed: $GUARD_FAIL)"
  exit 1
fi
echo "TEST RESULT: PASSED"
