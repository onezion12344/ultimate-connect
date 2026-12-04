package ai.onezion.phoneclip;

import android.content.Context;

import java.io.File;
import java.util.Collections;
import java.util.UUID;

/**
 * Package-private facade for the bundled ShortCuts app-button feature.
 *
 * <p>Default off. {@link #enable()} is the only way in, records explicit
 * consent, and reports {@code true} only after lifecycle state is durable.
 * {@link #disable()} stops recording but keeps the last receipt; clearing a
 * receipt is a separate, explicit, off-only action.
 *
 * <p>The host-owned lifecycle record and the module-owned receipt live in two
 * fixed app-private files ({@link ShortcutStore#LIFECYCLE_STORE} and
 * {@link ShortcutStore#RECEIPT_STORE}); the store writes a synced temp file and
 * atomically renames it, never writing through on failure. The feature needs no
 * system permission and performs no network, pasteboard, screen-reader,
 * key-interception, device, or external-service action. The catalog minimum is
 * version-free, so the feature is not gated on the host version beyond a valid
 * host fact.
 *
 * <p>Main-thread-only by contract: the UI opens this facade on the main thread
 * and the stored data is one lifecycle record plus one receipt.
 */
final class ShortcutPlugin {

    static final String FEATURE_ID = "shortcuts.appbutton";

    /** One metadata-only receipt for display: timestamp and cumulative count. */
    static final class Receipt {
        private final long atMs;
        private final int count;

        Receipt(long atMs, int count) {
            this.atMs = atMs;
            this.count = count;
        }

        long atMs() {
            return atMs;
        }

        int count() {
            return count;
        }
    }

    private final ShortcutStore store;

    ShortcutPlugin(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        File dir = app.getFilesDir();
        this.store = new ShortcutStore(descriptor(), hostFacts(hostVersion(app)),
                new File(dir, ShortcutStore.LIFECYCLE_STORE),
                new File(dir, ShortcutStore.RECEIPT_STORE));
    }

    FeatureState state() {
        return store.state();
    }

    boolean enable() {
        return store.enable();
    }

    boolean disable() {
        return store.disable();
    }

    boolean recordButtonTap() {
        return store.recordButtonTap(UUID.randomUUID().toString(),
                System.currentTimeMillis());
    }

    /** The last durable receipt, or {@code null} when none has been recorded. */
    Receipt latestReceipt() {
        if (!store.hasReceipt()) {
            return null;
        }
        return new Receipt(store.receiptAtMs(), store.receiptCount());
    }

    boolean clearReceipts() {
        return store.clearReceipts();
    }

    /** True when persisted plugin storage needs a newer app build. */
    boolean needsStorageUpdate() {
        return store.needsStorageUpdate();
    }

    private static FeatureCatalog.Descriptor descriptor() {
        return new FeatureCatalog.Descriptor(
                FEATURE_ID, "1.0.0", "0.0.0",
                Collections.emptyList(), Collections.emptyList());
    }

    private static String hostVersion(Context context) {
        try {
            String name = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).versionName;
            if (FeatureCatalog.isValidVersion(name)) {
                return name;
            }
        } catch (Exception unavailable) {
            // Version-free fallback; the descriptor minimum is 0.0.0.
        }
        return "0.0.0";
    }

    /**
     * Host facts for this zero-permission slice. A declared permission is
     * denied unless the host actually checks it; an empty descriptor passes
     * vacuously, and a later permission cannot be silently granted.
     */
    static FeatureState.HostFacts hostFacts(String version) {
        final String hostVersion =
                FeatureCatalog.isValidVersion(version) ? version : "0.0.0";
        return new FeatureState.HostFacts() {
            @Override
            public String version() {
                return hostVersion;
            }

            @Override
            public boolean hasPermission(String permission) {
                return false;
            }

            @Override
            public boolean supports(String capability) {
                return false;
            }
        };
    }
}
