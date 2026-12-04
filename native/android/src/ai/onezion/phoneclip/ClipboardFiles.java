package ai.onezion.phoneclip;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Retention policy for files downloaded into filesDir/share.
 *
 * The files referenced by the clip that was just published are never deleted.
 * Older downloads are capped at {@link #KEEP_OLDER} entries (newest first), so
 * the folder cannot grow without bound while a full batch stays pasteable.
 *
 * Pure java.io so the policy is host-testable without an Android runtime.
 */
final class ClipboardFiles {
    static final String MAC_PREFIX = "mac-";
    static final int KEEP_OLDER = 20;

    interface Deleter {
        boolean delete(File file);
    }

    private ClipboardFiles() {}

    /**
     * Files that should be deleted: every "mac-" file that is neither in
     * {@code keepNames} nor among the {@code keepOlder} newest of the rest.
     * Deterministic for equal timestamps (name is the tie-breaker).
     */
    static List<File> planPrune(File dir, Collection<String> keepNames, int keepOlder) {
        List<File> victims = new ArrayList<>();
        if (dir == null) return victims;
        File[] files;
        try {
            files = dir.listFiles((d, n) -> n.startsWith(MAC_PREFIX));
        } catch (RuntimeException e) {
            return victims;
        }
        if (files == null || files.length == 0) return victims;

        Set<String> keep = keepNames == null
                ? new HashSet<>() : new HashSet<>(keepNames);
        List<File> older = new ArrayList<>();
        for (File file : files) {
            if (!keep.contains(file.getName())) older.add(file);
        }
        if (older.size() <= Math.max(keepOlder, 0)) return victims;

        older.sort(RECENT_FIRST);
        for (int i = Math.max(keepOlder, 0); i < older.size(); i++) {
            victims.add(older.get(i));
        }
        return victims;
    }

    /** Deletes the planned victims. Returns how many files were deleted. */
    static int prune(File dir, Collection<String> keepNames, int keepOlder) {
        return prune(dir, keepNames, keepOlder, File::delete);
    }

    /**
     * Best-effort cleanup: listing and deleting problems are contained so a
     * cleanup failure can never fail the clip that was just published.
     */
    static int prune(File dir, Collection<String> keepNames, int keepOlder,
                     Deleter deleter) {
        List<File> victims;
        try {
            victims = planPrune(dir, keepNames, keepOlder);
        } catch (RuntimeException e) {
            return 0;
        }
        int deleted = 0;
        for (File file : victims) {
            try {
                if (deleter.delete(file)) deleted++;
            } catch (RuntimeException e) {
                // keep going: one stuck file must not strand the rest
            }
        }
        return deleted;
    }

    private static final Comparator<File> RECENT_FIRST = (a, b) -> {
        int byTime = Long.compare(b.lastModified(), a.lastModified());
        return byTime != 0 ? byTime : a.getName().compareTo(b.getName());
    };
}
