package ai.onezion.phoneclip;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Host regression for the clipboard download folder (filesDir/share).
 *
 * Defect: applyClipboardFiles published every URI of a 24+ file batch and then
 * pruned the folder to the newest 20 entries. Files still referenced by the
 * clipboard were deleted immediately, so pasting a full ordinary batch failed.
 *
 * Pure java.io on temporary, synthetic files: no Android runtime, no device,
 * no Gradle, no network.
 */
public class ClipboardFilesPruneTest {
    static int pass, fail;
    static File root;

    static void check(String name, boolean ok) {
        (ok ? System.out : System.err).println((ok ? "PASS  " : "FAIL  ") + name);
        if (ok) pass++; else fail++;
    }

    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory("clipboard-files-test").toFile();
        try {
            keepsEveryFileOfCurrentBatch();
            keepsCurrentBatchAndBoundedOlderFiles();
            repeatedBatchesStayBounded();
            oversizedBatchProtectsItself();
            ignoresFilesOutsideTheMacPrefix();
            missingOrNonDirectoryIsSafe();
            deleterFailureDoesNotAbortCleanup();
            planningIsDeterministicForEqualTimestamps();
            oddOrdinaryNamesAreProtected();
            negativeRetentionKeepsOnlyCurrentBatch();
        } finally {
            deleteTree(root);
        }
        System.out.println();
        System.out.println((pass + fail) + " checks, " + pass + " passed, " + fail + " failed");
        if (fail != 0) System.exit(1);
    }

    /** The exact regression: publishing 24 files must not delete any of them. */
    static void keepsEveryFileOfCurrentBatch() throws Exception {
        File dir = batchDir("batch-24");
        List<String> keep = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            String name = "mac-100-" + i + "-photo " + i + ".jpg";
            write(dir, name, 1_000L + i);
            keep.add(name);
        }

        int deleted = ClipboardFiles.prune(dir, keep, ClipboardFiles.KEEP_OLDER);

        int missing = 0;
        for (String name : keep) if (!exists(dir, name)) missing++;
        check("24-file batch: every published file survives prune (missing="
                + missing + ", deleted=" + deleted + ")", missing == 0);
        check("24-file batch: the current clip is still complete (count="
                + countMac(dir) + ")", countMac(dir) == 24);
    }

    /** Current batch is protected; only the newest capped older files survive. */
    static void keepsCurrentBatchAndBoundedOlderFiles() throws Exception {
        File dir = batchDir("mixed");
        for (int i = 0; i < 30; i++) write(dir, "mac-1-" + i + "-old.txt", 100L + i);

        List<String> keep = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            String name = "mac-200-" + i + "-new.txt";
            write(dir, name, 10_000L + i);
            keep.add(name);
        }

        ClipboardFiles.prune(dir, keep, ClipboardFiles.KEEP_OLDER);

        int missing = 0;
        for (String name : keep) if (!exists(dir, name)) missing++;
        check("mixed folder: all 24 current files survive", missing == 0);
        check("mixed folder: 20 newest older files are retained (count="
                + countMac(dir) + ")", countMac(dir) == 24 + 20);
        check("mixed folder: oldest older file is pruned", !exists(dir, "mac-1-0-old.txt"));
        check("mixed folder: 20th-newest older file is kept", exists(dir, "mac-1-10-old.txt"));
        check("mixed folder: newest older file is kept", exists(dir, "mac-1-29-old.txt"));
    }

    /** Repeated full batches must not accumulate files without bound. */
    static void repeatedBatchesStayBounded() throws Exception {
        File dir = batchDir("repeat");
        boolean allCurrentSurvived = true;
        int worst = 0;
        for (int round = 0; round < 5; round++) {
            List<String> keep = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                String name = "mac-" + (1_000 + round) + "-" + i + "-r.txt";
                write(dir, name, 50_000L + round * 100L + i);
                keep.add(name);
            }
            ClipboardFiles.prune(dir, keep, ClipboardFiles.KEEP_OLDER);
            for (String name : keep) if (!exists(dir, name)) allCurrentSurvived = false;
            worst = Math.max(worst, countMac(dir));
        }
        check("5 repeated 24-file batches: every current file survives each round",
                allCurrentSurvived);
        check("5 repeated 24-file batches: folder stays bounded (max=" + worst
                + " <= " + (24 + ClipboardFiles.KEEP_OLDER) + ")",
                worst <= 24 + ClipboardFiles.KEEP_OLDER);
    }

    /** A batch bigger than the older-file cap still protects itself. */
    static void oversizedBatchProtectsItself() throws Exception {
        File dir = batchDir("oversized");
        for (int i = 0; i < 5; i++) write(dir, "mac-1-" + i + "-old.txt", 100L + i);

        List<String> keep = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            String name = "mac-300-" + i + "-big.txt";
            write(dir, name, 9_000L + i);
            keep.add(name);
        }
        ClipboardFiles.prune(dir, keep, ClipboardFiles.KEEP_OLDER);
        int missing = 0;
        for (String name : keep) if (!exists(dir, name)) missing++;
        check("30-file batch (above the older-file cap): all published files survive",
                missing == 0);
        check("30-file batch: the 5 older files also fit under the cap (count="
                + countMac(dir) + ")", countMac(dir) == 35);

        String solo = "mac-301-0-next.txt";
        write(dir, solo, 99_000L);
        ClipboardFiles.prune(dir, Collections.singletonList(solo), ClipboardFiles.KEEP_OLDER);
        check("next batch: previous files collapse to the 20 newest (count="
                + countMac(dir) + ")", countMac(dir) == 21);
        check("next batch: current file survives", exists(dir, solo));
        check("next batch: oldest of the previous batch is pruned",
                !exists(dir, "mac-300-0-big.txt"));
        check("next batch: newest of the previous batch is kept",
                exists(dir, "mac-300-29-big.txt"));
    }

    /** ShareActivity's local files live in the same folder and must be left alone. */
    static void ignoresFilesOutsideTheMacPrefix() throws Exception {
        File dir = batchDir("prefix");
        for (int i = 0; i < 25; i++) write(dir, "mac-500-" + i + "-clip.txt", 1_000L + i);
        write(dir, "share-local.txt", 1L);
        write(dir, "1700000000-0-report.pdf", 2L);

        ClipboardFiles.prune(dir, Collections.emptyList(), ClipboardFiles.KEEP_OLDER);
        check("non-mac files are never pruned",
                exists(dir, "share-local.txt") && exists(dir, "1700000000-0-report.pdf"));
        check("mac files are trimmed to the older-file cap (count=" + countMac(dir) + ")",
                countMac(dir) == ClipboardFiles.KEEP_OLDER);
    }

    /** Cleanup is best effort: bad arguments or a non-directory must not throw. */
    static void missingOrNonDirectoryIsSafe() throws Exception {
        int missing = ClipboardFiles.prune(
                new File(root, "does-not-exist"), Collections.emptyList(),
                ClipboardFiles.KEEP_OLDER);
        check("missing folder: prune returns 0", missing == 0);

        File fileAsDir = new File(root, "plain-file");
        Files.write(fileAsDir.toPath(), new byte[] { 1 });
        int notDir = ClipboardFiles.prune(fileAsDir, Collections.emptyList(),
                ClipboardFiles.KEEP_OLDER);
        check("regular file as folder: prune returns 0", notDir == 0);
    }

    /** One failing delete must not abort the rest of the cleanup or throw. */
    static void deleterFailureDoesNotAbortCleanup() throws Exception {
        File dir = batchDir("delete-failure");
        write(dir, "mac-700-a.txt", 1_000L);
        write(dir, "mac-700-b.txt", 2_000L);
        write(dir, "mac-700-c.txt", 3_000L);
        write(dir, "mac-700-d.txt", 4_000L);
        write(dir, "mac-700-e.txt", 5_000L);

        boolean threw = false;
        int deleted = -1;
        try {
            deleted = ClipboardFiles.prune(dir, Collections.emptyList(), 2, f -> {
                if (f.getName().equals("mac-700-a.txt")) {
                    throw new SecurityException("simulated cleanup failure");
                }
                return f.delete();
            });
        } catch (RuntimeException e) {
            threw = true;
        }

        check("a throwing delete is contained", !threw);
        check("remaining deletions still run (deleted=" + deleted + ")", deleted == 2);
        check("failed victim is left in place", exists(dir, "mac-700-a.txt"));
        check("the other planned victims are removed", !exists(dir, "mac-700-b.txt")
                && !exists(dir, "mac-700-c.txt"));
        check("retained files are untouched", exists(dir, "mac-700-d.txt")
                && exists(dir, "mac-700-e.txt"));
    }

    /** Equal timestamps must not make the plan order random between calls. */
    static void planningIsDeterministicForEqualTimestamps() throws Exception {
        File dir = batchDir("ties");
        long t = 5_000L;
        for (String name : new String[] {
                "mac-800-d.txt", "mac-800-b.txt", "mac-800-a.txt", "mac-800-c.txt" }) {
            write(dir, name, t);
        }
        List<String> first = planNames(dir, Collections.emptyList(), 2);
        List<String> second = planNames(dir, Collections.emptyList(), 2);
        check("equal timestamps: the pruning plan is stable across calls",
                first.equals(second));
        check("equal timestamps: exactly two older files are pruned (plan=" + first + ")",
                first.size() == 2);
    }

    /** Ordinary but URI-hostile display names must be protected by exact name. */
    static void oddOrdinaryNamesAreProtected() throws Exception {
        File dir = batchDir("odd-names");
        List<String> keep = Arrays.asList(
                "mac-900-0-holiday photo #2 100%.jpg",
                "mac-900-1-账单 2026?.pdf",
                "mac-900-2-a&b=c.txt");
        for (int i = 0; i < keep.size(); i++) write(dir, keep.get(i), 1_000L + i);

        ClipboardFiles.prune(dir, keep, 0);
        int missing = 0;
        for (String name : keep) if (!exists(dir, name)) missing++;
        check("ordinary names with spaces, #, %, ?, &, = and CJK survive retention",
                missing == 0);
    }

    /** Defensive clamp: a negative cap behaves as zero and keeps the batch. */
    static void negativeRetentionKeepsOnlyCurrentBatch() throws Exception {
        File dir = batchDir("negative-cap");
        for (int i = 0; i < 3; i++) write(dir, "mac-950-" + i + "-old.txt", 1_000L + i);
        String current = "mac-951-0-cur.txt";
        write(dir, current, 9_000L);

        int deleted = ClipboardFiles.prune(dir, Collections.singletonList(current), -5);
        check("negative cap behaves as zero (deleted=" + deleted + ", count="
                + countMac(dir) + ")", deleted == 3 && countMac(dir) == 1
                && exists(dir, current));
    }

    // ---- helpers ----------------------------------------------------------

    static File batchDir(String name) throws IOException {
        File dir = new File(root, name);
        if (!dir.mkdirs()) throw new IOException("could not create " + dir);
        return dir;
    }

    static void write(File dir, String name, long mtime) throws IOException {
        File file = new File(dir, name);
        Files.write(file.toPath(), ("synthetic-" + name).getBytes(StandardCharsets.UTF_8));
        if (!file.setLastModified(mtime)) {
            throw new IOException("could not set mtime on " + file);
        }
    }

    static boolean exists(File dir, String name) {
        return new File(dir, name).isFile();
    }

    static int countMac(File dir) {
        File[] files = dir.listFiles((d, n) -> n.startsWith("mac-"));
        return files == null ? -1 : files.length;
    }

    static List<String> planNames(File dir, java.util.Collection<String> keep, int keepOlder) {
        List<String> names = new ArrayList<>();
        for (File file : ClipboardFiles.planPrune(dir, keep, keepOlder)) {
            names.add(file.getName());
        }
        return names;
    }

    static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
