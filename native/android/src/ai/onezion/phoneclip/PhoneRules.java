package ai.onezion.phoneclip;

/**
 * The pure decisions behind the Android tool backend, so they are host-tested:
 * inline-vs-download by size and MIME, the MediaStore exclusion predicate for
 * the Mac's own receive folders, and the newest-first sort. PhoneTools only
 * performs the I/O. (The inSampleSize computation lives in
 * {@link PhoneFiles#sampleSize} for the same reason.)
 */
final class PhoneRules {
    static final String INLINE_IMAGE = "image";
    static final String INLINE_TEXT = "text";
    static final String INLINE_DOWNLOAD = "download";

    static final String EXCLUDE_DOWNLOAD = "Download/ZionConnect%";
    static final String EXCLUDE_DOCUMENTS = "Documents/ZionConnect%";

    static String inlineChoice(String mime, long size) {
        if (mime != null && mime.startsWith("image/")
                && size <= PhoneFiles.MAX_IMAGE_INLINE) {
            return INLINE_IMAGE;
        }
        if (size <= PhoneFiles.MAX_TEXT_INLINE) return INLINE_TEXT;
        return INLINE_DOWNLOAD;
    }

    /** Matches Media.newestPhoto: the Mac's receive folders are not new photos. */
    static String photoSelection(String relativePathColumn) {
        return "(" + relativePathColumn + " IS NULL OR (" + relativePathColumn
                + " NOT LIKE ? AND " + relativePathColumn + " NOT LIKE ?))";
    }

    static String photoSelection(String relativePathColumn, String dateColumn,
                                 boolean since) {
        String base = photoSelection(relativePathColumn);
        return since ? base + " AND " + dateColumn + " >= ?" : base;
    }

    static String[] photoArgs(long since) {
        if (since > 0) {
            return new String[] {EXCLUDE_DOWNLOAD, EXCLUDE_DOCUMENTS,
                    String.valueOf(since)};
        }
        return new String[] {EXCLUDE_DOWNLOAD, EXCLUDE_DOCUMENTS};
    }

    static String photoSort(String dateColumn, String idColumn) {
        return dateColumn + " DESC, " + idColumn + " DESC";
    }

    private PhoneRules() {}
}
