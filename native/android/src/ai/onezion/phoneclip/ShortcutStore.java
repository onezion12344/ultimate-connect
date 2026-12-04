package ai.onezion.phoneclip;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Durable state for the ShortCuts app-button plugin.
 *
 * <p>Two fixed app-private files are supplied by the host:
 * {@link #LIFECYCLE_STORE} holds the host-owned {@link FeatureState} record and
 * {@link #RECEIPT_STORE} holds the module-owned last receipt plus its count.
 * A receipt write can therefore never rewrite lifecycle state, and a lifecycle
 * write can never rewrite a receipt.
 *
 * <p>Writes go to a same-directory temp file, are synced with
 * {@code FileDescriptor.sync()}, and only then replace the target with
 * {@code renameTo}. A failed write never touches the target and removes its own
 * temp, so a reopened store always reads the last durable record. No platform
 * preference store (and no write-through on failure) is used.
 *
 * <p>The class is Android-free: only {@code java.io} and {@code java.nio.charset}
 * APIs available on the 29 minimum SDK are used. Storage is one record per
 * namespace, so the main-thread-only UI contract is sufficient.
 *
 * <p>Unknown or newer persisted schemas fail closed. Only the exact current
 * lifecycle schema is interpreted; a newer lifecycle record reads as
 * {@link FeatureState.Status#UPDATE_REQUIRED} and is never overwritten, an
 * older one reads as off. A newer receipt record is hidden and never
 * overwritten.
 */
final class ShortcutStore {

    /** Host-owned lifecycle file name under the app-private files directory. */
    static final String LIFECYCLE_STORE = "shortcuts_host_lifecycle";

    /** Module-owned receipt file name under the app-private files directory. */
    static final String RECEIPT_STORE = "shortcuts_module_receipts";

    /** Temp suffix for the atomic same-directory replace. */
    static final String TEMP_SUFFIX = ".tmp";

    /** Bump only with a receipt migration; a newer record is never overwritten. */
    static final int RECEIPT_SCHEMA = 1;

    /** Keeps the single cumulative counter small and non-negative. */
    static final int MAX_RECEIPT_COUNT = 1_000_000;

    /** Refuses to read an implausibly large state file. */
    static final int MAX_FILE_BYTES = 64 * 1024;

    static final String L_SCHEMA = "lifecycle_schema";
    static final String L_ID = "lifecycle_id";
    static final String L_INSTALLED = "lifecycle_installed";
    static final String L_ENABLED = "lifecycle_enabled";
    static final String L_CONSENT = "lifecycle_consent";
    static final String L_STATUS = "lifecycle_status";

    static final String R_SCHEMA = "receipt_schema";
    static final String R_EVENT_ID = "receipt_event_id";
    static final String R_AT_MS = "receipt_at_ms";
    static final String R_COUNT = "receipt_count";

    private final FeatureCatalog.Descriptor descriptor;
    private final FeatureStore features;
    private final File lifecycleFile;
    private final File receiptFile;

    /** Last durable lifecycle record, or null when none exists. */
    private FeatureState durableLifecycle;

    /** True when the host cannot interpret the persisted lifecycle schema. */
    private boolean lifecycleFuture;

    /** True when the module cannot interpret the persisted receipt schema. */
    private boolean receiptFuture;

    /** True when any readable receipt record exists. */
    private boolean receiptStored;

    private boolean hasReceipt;
    private String receiptEventId;
    private long receiptAtMs;
    private int receiptCount;

    ShortcutStore(FeatureCatalog.Descriptor descriptor, FeatureState.HostFacts host,
            File lifecycleFile, File receiptFile) {
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(host, "host");
        this.lifecycleFile = Objects.requireNonNull(lifecycleFile, "lifecycleFile");
        this.receiptFile = Objects.requireNonNull(receiptFile, "receiptFile");
        this.features = new FeatureStore(FeatureCatalog.of(descriptor), host);
        loadLifecycle();
        loadReceipt();
    }

    // ------------------------------------------------------------- lifecycle

    FeatureState state() {
        return features.state(descriptor.id());
    }

    /** True when either persisted namespace has a newer schema than this build. */
    boolean needsStorageUpdate() {
        return lifecycleFuture || receiptFuture;
    }

    boolean enable() {
        if (lifecycleFuture) {
            return false;
        }
        FeatureState.Result result = features.activate(descriptor.id(), true);
        if (result != FeatureState.Result.OK) {
            rollbackLifecycle();
            return false;
        }
        FeatureState next = features.state(descriptor.id());
        if (!writeLifecycle(next)) {
            rollbackLifecycle();
            return false;
        }
        durableLifecycle = next;
        return true;
    }

    boolean disable() {
        if (lifecycleFuture) {
            return false;
        }
        FeatureState.Result result = features.disable(descriptor.id());
        if (result != FeatureState.Result.OK) {
            rollbackLifecycle();
            return false;
        }
        FeatureState next = features.state(descriptor.id());
        if (!writeLifecycle(next)) {
            rollbackLifecycle();
            return false;
        }
        durableLifecycle = next;
        return true;
    }

    // --------------------------------------------------------------- receipt

    boolean hasReceipt() {
        return hasReceipt;
    }

    String receiptEventId() {
        return receiptEventId;
    }

    long receiptAtMs() {
        return receiptAtMs;
    }

    int receiptCount() {
        return receiptCount;
    }

    /**
     * Records one real app-button tap. The caller supplies the event id and
     * clock; the plugin generates a UUID and wall-clock time. The existing
     * app-button ingress is the only formatter, so fixed receipt fields cannot
     * drift.
     */
    boolean recordButtonTap(String eventId, long atMs) {
        FeatureState state = state();
        if (state == null || !state.enabled() || receiptFuture) {
            return false;
        }
        int nextCount = hasReceipt ? receiptCount + 1 : 1;
        if (nextCount < 1 || nextCount > MAX_RECEIPT_COUNT) {
            return false;
        }
        try {
            if (ShortcutIngressSource.appButtonReceipt(true, eventId, atMs, nextCount) == null) {
                return false;
            }
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        Map<String, String> values = new LinkedHashMap<>();
        values.put(R_SCHEMA, Integer.toString(RECEIPT_SCHEMA));
        values.put(R_EVENT_ID, eventId);
        values.put(R_AT_MS, Long.toString(atMs));
        values.put(R_COUNT, Integer.toString(nextCount));
        if (!write(receiptFile, values)) {
            return false;
        }
        receiptStored = true;
        hasReceipt = true;
        receiptEventId = eventId;
        receiptAtMs = atMs;
        receiptCount = nextCount;
        return true;
    }

    /** Explicit clear only, and only while the feature is off. */
    boolean clearReceipts() {
        FeatureState state = state();
        if (state != null && state.enabled()) {
            return false;
        }
        if (lifecycleFuture || receiptFuture) {
            return false;
        }
        if (!receiptStored) {
            return true;
        }
        Map<String, String> empty = new LinkedHashMap<>();
        if (!write(receiptFile, empty)) {
            return false;
        }
        receiptStored = false;
        hasReceipt = false;
        receiptEventId = null;
        receiptAtMs = 0L;
        receiptCount = 0;
        return true;
    }

    // ---------------------------------------------------------------- loader

    private void loadLifecycle() {
        Map<String, String> values = read(lifecycleFile);
        Integer schema = parseInt(values.get(L_SCHEMA));
        if (schema == null) {
            return;
        }
        if (schema < FeatureState.CURRENT_SCHEMA) {
            // Older or unknown schema: never interpret it as current. An
            // explicit enable may replace it.
            return;
        }
        if (schema > FeatureState.CURRENT_SCHEMA) {
            lifecycleFuture = true;
            FeatureState locked = FeatureState.of(descriptor.id(), false, false, false,
                    true, schema, FeatureState.Status.UPDATE_REQUIRED,
                    "record schema is newer than host");
            features.restore(locked);
            return;
        }
        if (!descriptor.id().equals(values.get(L_ID))) {
            return;
        }
        Boolean installed = parseBoolean(values.get(L_INSTALLED));
        Boolean enabled = parseBoolean(values.get(L_ENABLED));
        Boolean consent = parseBoolean(values.get(L_CONSENT));
        if (installed == null || enabled == null || consent == null) {
            return;
        }
        FeatureState.Status status = FeatureState.Status.parse(values.get(L_STATUS));
        try {
            FeatureState stored = FeatureState.of(descriptor.id(), installed, enabled,
                    consent, true, schema, status, "");
            durableLifecycle = stored;
            features.restore(stored);
        } catch (RuntimeException invalid) {
            // Corrupt data reads as off; an explicit enable may replace it.
            durableLifecycle = null;
        }
    }

    private void loadReceipt() {
        Map<String, String> values = read(receiptFile);
        receiptStored = !values.isEmpty();
        Integer schema = parseInt(values.get(R_SCHEMA));
        if (schema == null) {
            return;
        }
        if (schema > RECEIPT_SCHEMA) {
            receiptFuture = true;
            return;
        }
        if (schema != RECEIPT_SCHEMA) {
            return;
        }
        String eventId = values.get(R_EVENT_ID);
        Long atMs = parseLong(values.get(R_AT_MS));
        Integer count = parseInt(values.get(R_COUNT));
        if (eventId == null || atMs == null || atMs < 0L
                || count == null || count < 1 || count > MAX_RECEIPT_COUNT) {
            return;
        }
        try {
            ShortcutReceipt.jsonSafeEventId(eventId);
        } catch (IllegalArgumentException invalid) {
            return;
        }
        hasReceipt = true;
        receiptEventId = eventId;
        receiptAtMs = atMs;
        receiptCount = count;
    }

    // ----------------------------------------------------------------- files

    /** Same-directory temp path used for the atomic replace. */
    static File tempFile(File file) {
        File parent = file.getParentFile();
        return parent == null
                ? new File(file.getPath() + TEMP_SUFFIX)
                : new File(parent, file.getName() + TEMP_SUFFIX);
    }

    private static Map<String, String> read(File file) {
        Map<String, String> values = new LinkedHashMap<>();
        if (file == null || !file.isFile()) {
            return values;
        }
        byte[] bytes = readBytes(file);
        if (bytes == null) {
            return values;
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        int start = 0;
        while (start <= text.length()) {
            int end = text.indexOf('\n', start);
            if (end < 0) {
                end = text.length();
            }
            String line = text.substring(start, end);
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            int split = line.indexOf('=');
            if (split > 0) {
                values.put(line.substring(0, split), line.substring(split + 1));
            }
            if (end == text.length()) {
                break;
            }
            start = end + 1;
        }
        return values;
    }

    private static byte[] readBytes(File file) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_FILE_BYTES) {
                    return null;
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (IOException | RuntimeException unreadable) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // Read result is already decided.
                }
            }
        }
    }

    /**
     * Syncs a temp file and renames it over the target. Returns {@code true}
     * only after the rename succeeds; on any failure the target is untouched
     * and the temp is removed.
     */
    private static boolean write(File file, Map<String, String> values) {
        if (file == null) {
            return false;
        }
        File temp = tempFile(file);
        if (temp.exists() && !temp.delete()) {
            return false;
        }
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(temp);
            StringBuilder text = new StringBuilder();
            for (Map.Entry<String, String> entry : values.entrySet()) {
                text.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
            }
            out.write(text.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
            out.close();
            out = null;
            return temp.renameTo(file);
        } catch (IOException | RuntimeException failure) {
            return false;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                    // Best effort before temp cleanup.
                }
            }
            if (temp.exists()) {
                temp.delete();
            }
        }
    }

    // ---------------------------------------------------------------- parser

    private static Integer parseInt(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static Long parseLong(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static Boolean parseBoolean(String value) {
        if ("true".equals(value)) {
            return Boolean.TRUE;
        }
        if ("false".equals(value)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private boolean writeLifecycle(FeatureState state) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put(L_SCHEMA, Integer.toString(state.schemaVersion()));
        values.put(L_ID, state.id());
        values.put(L_INSTALLED, Boolean.toString(state.installed()));
        values.put(L_ENABLED, Boolean.toString(state.enabled()));
        values.put(L_CONSENT, Boolean.toString(state.consent()));
        values.put(L_STATUS, state.status().name());
        return write(lifecycleFile, values);
    }

    private void rollbackLifecycle() {
        FeatureState durable = durableLifecycle;
        if (durable == null) {
            features.restore(FeatureState.initial(descriptor.id()));
        } else {
            features.restore(durable);
        }
    }
}
