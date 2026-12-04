package ai.onezion.phoneclip;

import java.util.Locale;

/** One downloadable model. S2 adds entries, not fields. */
final class ModelEntry {
    final String id;
    final String displayName;
    final String role;        // multimodal | document | ...
    final String runtime;     // litertlm | llamacpp
    final String fileName;
    final long sizeBytes;
    final String sha256;
    final String downloadUrl;
    final String license;

    ModelEntry(String id, String displayName, String role, String runtime,
               String fileName, long sizeBytes, String sha256,
               String downloadUrl, String license) {
        this.id = id;
        this.displayName = displayName;
        this.role = role;
        this.runtime = runtime;
        this.fileName = fileName;
        this.sizeBytes = sizeBytes;
        this.sha256 = sha256;
        this.downloadUrl = downloadUrl;
        this.license = license;
    }

    String sizeLabel() {
        if (sizeBytes >= 1_000_000_000L) {
            return String.format(Locale.US, "%.1f GB", sizeBytes / 1e9);
        }
        return String.format(Locale.US, "%.0f MB", sizeBytes / 1e6);
    }
}
