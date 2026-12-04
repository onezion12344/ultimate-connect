package ai.onezion.phoneclip;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Serves files under filesDir (clip images and the downloaded update APK) as
 * content URIs. Clipboard and the installer get a temporary read grant.
 */
public class ClipProvider extends ContentProvider {
    static final String AUTHORITY = "ai.onezion.phoneclip.files";

    @Override
    public boolean onCreate() {
        return true;
    }

    private File readableFile(Uri uri) throws FileNotFoundException {
        try {
            File root = getContext().getFilesDir().getCanonicalFile();
            File file = new File(root, uri.getPath()).getCanonicalFile();
            if (file.getPath().startsWith(root.getPath() + File.separator) && file.isFile()) {
                return file;
            }
        } catch (Exception ignored) {
            // Use the same result for invalid and missing entries.
        }
        throw new FileNotFoundException("Clipboard file is unavailable");
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(readableFile(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        String[] cols = projection == null
                ? new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE } : projection;
        android.database.MatrixCursor cursor = new android.database.MatrixCursor(cols);
        try {
            File file = readableFile(uri);
            Object[] row = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = file.getName();
                else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = file.length();
            }
            cursor.addRow(row);
        } catch (FileNotFoundException ignored) {
            // Do not report metadata for a file the receiver cannot open.
        }
        return cursor;
    }

    @Override public String getType(Uri uri) {
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase();
        if (path.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (path.endsWith(".mp4")) return "video/mp4";
        if (path.endsWith(".m4a")) return "audio/mp4";
        if (path.endsWith(".mp3")) return "audio/mpeg";
        if (path.endsWith(".pdf")) return "application/pdf";
        if (path.endsWith(".txt")) return "text/plain";
        if (path.endsWith(".jpg") || path.endsWith(".jpeg")) return "image/jpeg";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".webm")) return "video/webm";
        if (path.endsWith(".mkv")) return "video/x-matroska";
        if (path.endsWith(".wav")) return "audio/wav";
        return "application/octet-stream";
    }

    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection,
                                String[] selectionArgs) { return 0; }
}
