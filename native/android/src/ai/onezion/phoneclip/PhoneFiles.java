package ai.onezion.phoneclip;

import java.io.File;
import java.io.IOException;
import java.net.URLConnection;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Path confinement and directory listing for the read-only file tools.
 * Pure Java: the root is passed in so every rule is host-tested against a
 * temporary directory.
 *
 * The same confinement as the sidecar: everything resolves inside
 * /storage/emulated/0, ".." is refused before canonicalisation, a symlink that
 * resolves outside the root is refused, and Android/data + Android/obb are
 * hidden from both listing and direct access.
 */
final class PhoneFiles {
    static final String ROOT_PATH = "/storage/emulated/0";
    /** Hard cap on entries kept in memory for one listing. */
    static final int MAX_SCAN = 20_000;
    static final long MAX_IMAGE_INLINE = 4L * 1024 * 1024;
    static final long MAX_TEXT_INLINE = 256L * 1024;
    static final int MAX_TRANSCRIPT_BYTES = 256 * 1024;
    static final long MAX_DECODE_BYTES = 16L * 1024 * 1024;
    static final long MAX_DECODE_PIXELS = MAX_DECODE_BYTES / 4;

    static final class Denied extends Exception {
        Denied(String message) { super(message); }
    }

    static final class Entry {
        final String name;
        final boolean dir;
        final long size;
        final long modified;

        Entry(String name, boolean dir, long size, long modified) {
            this.name = name;
            this.dir = dir;
            this.size = size;
            this.modified = modified;
        }
    }

    static final class Listing {
        final List<Entry> entries;
        final int total;
        final boolean truncated;

        Listing(List<Entry> entries, int total, boolean truncated) {
            this.entries = entries;
            this.total = total;
            this.truncated = truncated;
        }
    }

    static File resolve(File root, String path) throws Denied {
        if (root == null) throw new Denied("no storage root");
        String p = path == null ? "" : path.trim();
        if (p.isEmpty()) p = "/sdcard";
        if (p.indexOf('\0') >= 0) throw new Denied("invalid path");
        if (!p.startsWith("/")) throw new Denied("path must be absolute");
        p = mapAliases(p, rootPath(root));
        for (String segment : p.split("/")) {
            if ("..".equals(segment)) throw new Denied("'..' is not allowed");
        }
        try {
            File rootCanon = root.getCanonicalFile();
            File target = new File(p).getCanonicalFile();
            if (!target.toPath().startsWith(rootCanon.toPath())) {
                throw new Denied("path is outside /storage/emulated/0");
            }
            if (hidden(rootCanon, target)) {
                throw new Denied("Android/data and Android/obb are hidden");
            }
            return target;
        } catch (IOException e) {
            throw new Denied("cannot resolve path");
        } catch (RuntimeException e) {
            throw new Denied("invalid path");
        }
    }

    static Listing list(File root, String path, int limit) throws Denied {
        if (limit < 1) throw new Denied("limit must be at least 1");
        File dir = resolve(root, path);
        if (!dir.isDirectory()) throw new Denied("not a directory");
        File[] children = dir.listFiles();
        if (children == null) throw new Denied("directory is not readable");
        File rootCanon;
        try {
            rootCanon = root.getCanonicalFile();
        } catch (IOException e) {
            throw new Denied("cannot resolve path");
        }
        List<Entry> kept = new ArrayList<>();
        int total = 0;
        for (File child : children) {
            File canonical;
            try {
                canonical = child.getCanonicalFile();
            } catch (IOException e) {
                continue;
            }
            // A symlink that resolves outside the root must not even be named.
            if (!canonical.toPath().startsWith(rootCanon.toPath())) continue;
            if (hidden(rootCanon, canonical)) continue;
            total++;
            if (kept.size() < MAX_SCAN) {
                boolean isDir = child.isDirectory();
                kept.add(new Entry(child.getName(), isDir,
                        isDir ? 0 : child.length(), child.lastModified()));
            }
        }
        kept.sort((a, b) -> {
            if (a.dir != b.dir) return a.dir ? -1 : 1;
            int c = a.name.compareToIgnoreCase(b.name);
            return c != 0 ? c : a.name.compareTo(b.name);
        });
        int take = Math.min(limit, kept.size());
        return new Listing(new ArrayList<>(kept.subList(0, take)), total, total > limit);
    }

    static String mimeOf(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 ? n.substring(dot + 1) : "";
        switch (ext) {
            case "jpg":
            case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "heic":
            case "heif": return "image/heic";
            case "bmp": return "image/bmp";
            case "txt":
            case "log":
            case "md": return "text/plain";
            case "json": return "application/json";
            case "csv": return "text/csv";
            case "xml": return "application/xml";
            case "html":
            case "htm": return "text/html";
            case "pdf": return "application/pdf";
            case "mp4": return "video/mp4";
            case "m4a": return "audio/mp4";
            case "mp3": return "audio/mpeg";
            case "wav": return "audio/wav";
            case "zip": return "application/zip";
            default:
                String guessed = URLConnection.guessContentTypeFromName(name);
                return guessed == null ? "application/octet-stream" : guessed;
        }
    }

    /**
     * Smallest power of two that keeps the decoded bitmap within 16 MB
     * (ARGB_8888) and no more than 2x maxPx on the long edge. A 4080x3060
     * photo at max_px 2048 decodes at sample 2, not at full size.
     */
    static int sampleSize(int width, int height, int maxPx) {
        if (width <= 0 || height <= 0 || maxPx <= 0) return 1;
        long pixels = (long) width * height;
        long longEdge = Math.max(width, height);
        int sample = 1;
        while (longEdge / sample > (long) maxPx * 2
                || pixels / ((long) sample * sample) > MAX_DECODE_PIXELS) {
            sample <<= 1;
            if (sample <= 0) return 1 << 30;
        }
        return sample;
    }

    /** True when the bytes are valid UTF-8 and contain no NUL. */
    static boolean isUtf8Text(byte[] data, int len) {
        if (data == null || len < 0 || len > data.length) return false;
        for (int i = 0; i < len; i++) {
            if (data[i] == 0) return false;
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            decoder.decode(ByteBuffer.wrap(data, 0, len));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    /** Cut a string so its UTF-8 form fits in maxBytes without splitting a character. */
    static String capUtf8(String s, int maxBytes) {
        if (s == null) return "";
        if (s.getBytes(StandardCharsets.UTF_8).length <= maxBytes) return s;
        int lo = 0;
        int hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (s.substring(0, mid).getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        if (lo > 0 && lo < s.length() && Character.isHighSurrogate(s.charAt(lo - 1))) lo--;
        return s.substring(0, lo);
    }

    private static String rootPath(File root) {
        String p = root.getAbsolutePath();
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    private static String mapAliases(String path, String rootPath) {
        if (path.equals("/sdcard") || path.equals(ROOT_PATH)
                || path.equals("/storage/self/primary")) {
            return rootPath;
        }
        String[] prefixes = {"/sdcard/", ROOT_PATH + "/", "/storage/self/primary/"};
        for (String prefix : prefixes) {
            if (path.startsWith(prefix)) return rootPath + "/" + path.substring(prefix.length());
        }
        return path;
    }

    private static boolean hidden(File rootCanon, File target) {
        if (target.equals(rootCanon)) return false;
        String[] parts = rootCanon.toPath().relativize(target.toPath()).toString()
                .split(File.separator);
        // Case-insensitive: a case variant must not defeat the hiding rule.
        return parts.length >= 2 && "Android".equalsIgnoreCase(parts[0])
                && ("data".equalsIgnoreCase(parts[1])
                        || "obb".equalsIgnoreCase(parts[1]));
    }

    private PhoneFiles() {}
}
