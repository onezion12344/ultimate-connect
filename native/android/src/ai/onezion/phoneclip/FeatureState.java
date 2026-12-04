package ai.onezion.phoneclip;

import java.util.Objects;

/**
 * Immutable lifecycle state for one bundled feature, plus the pure transitions
 * the host applies to it.
 *
 * <p>The four axes are deliberately independent:
 * {@code installed}, {@code enabled}, {@code consent}, and
 * {@code permissionGranted}. Installing code never grants a permission;
 * disabling never uninstalls; revoking a permission never removes consent or
 * install state. {@code status} is the display/decision summary.
 *
 * <p>The host owns this record only. Module content lives in the module and is
 * never passed here, so every transition necessarily retains it. Slice 1 has
 * no destructive clear operation.
 *
 * <p>No Android imports: this is plain Java, testable on a JVM.
 */
public final class FeatureState {

    /** Bump only with a migration; a newer persisted schema is update-gated. */
    public static final int CURRENT_SCHEMA = 1;

    /**
     * Display state. There is intentionally no {@code DATA_REMOVED} value:
     * removing module data is a separate, later contract, not slice 1.
     */
    public enum Status {
        AVAILABLE,
        DISABLED,
        ENABLED,
        NEEDS_PERMISSION,
        DEGRADED,
        UPDATE_REQUIRED;

        /**
         * Unknown, null, or differently-cased tokens read as {@link #AVAILABLE}
         * (off). A host must never guess its way into enabling a feature.
         */
        public static Status parse(String raw) {
            if (raw == null) {
                return AVAILABLE;
            }
            String trimmed = raw.trim();
            for (Status status : values()) {
                if (status.name().equals(trimmed)) {
                    return status;
                }
            }
            return AVAILABLE;
        }
    }

    /** Outcome code for a transition. */
    public enum Result {
        OK,
        REFUSED,
        UNSUPPORTED,
        NEEDS_PERMISSION,
        UPDATE_REQUIRED,
        DEGRADED,
        DENIED
    }

    /**
     * Host facts the lifecycle needs. Implementations are host-owned; a module
     * never supplies or overrides them.
     */
    public interface HostFacts {
        String version();

        boolean hasPermission(String permission);

        boolean supports(String capability);
    }

    /** New state plus the result code for the attempted transition. */
    public static final class Outcome {
        private final FeatureState state;
        private final Result result;

        Outcome(FeatureState state, Result result) {
            this.state = state;
            this.result = result;
        }

        public FeatureState state() {
            return state;
        }

        public Result result() {
            return result;
        }
    }

    private final String id;
    private final boolean installed;
    private final boolean enabled;
    private final boolean consent;
    private final boolean permissionGranted;
    private final int schemaVersion;
    private final Status status;
    private final String note;

    private FeatureState(String id, boolean installed, boolean enabled, boolean consent,
            boolean permissionGranted, int schemaVersion, Status status, String note) {
        this.id = id;
        this.installed = installed;
        this.enabled = enabled;
        this.consent = consent;
        this.permissionGranted = permissionGranted;
        this.schemaVersion = schemaVersion;
        this.status = status;
        this.note = note;
    }

    /** Off-by-default record for a cataloged feature. */
    public static FeatureState initial(String id) {
        return of(id, false, false, false, false, CURRENT_SCHEMA, Status.AVAILABLE, "");
    }

    /**
     * Rebuilds a record, for example from host-owned persistence. Inconsistent
     * combinations are accepted here and failed off by {@link #restore}.
     */
    public static FeatureState of(String id, boolean installed, boolean enabled,
            boolean consent, boolean permissionGranted, int schemaVersion,
            Status status, String note) {
        if (!FeatureCatalog.isValidId(id)) {
            throw new IllegalArgumentException("invalid feature id: " + id);
        }
        if (schemaVersion < 0) {
            throw new IllegalArgumentException("negative schema version: " + schemaVersion);
        }
        if (status == null) {
            throw new IllegalArgumentException("status is required");
        }
        return new FeatureState(id, installed, enabled, consent, permissionGranted,
                schemaVersion, status, note == null ? "" : note);
    }

    public String id() {
        return id;
    }

    public boolean installed() {
        return installed;
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean consent() {
        return consent;
    }

    public boolean permissionGranted() {
        return permissionGranted;
    }

    public int schemaVersion() {
        return schemaVersion;
    }

    public Status status() {
        return status;
    }

    public String note() {
        return note;
    }

    /**
     * Install/activate with explicit user consent. Consent is never inferred
     * from install state, and activation never grants a permission.
     */
    public Outcome activate(FeatureCatalog.Descriptor descriptor, HostFacts host,
            boolean consentGiven) {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(host, "host");
        if (!descriptor.id().equals(id)) {
            return new Outcome(this, Result.UNSUPPORTED);
        }
        if (enabled) {
            boolean granted = permissionsGranted(descriptor, host);
            if (!granted) {
                return new Outcome(stopped(Status.NEEDS_PERMISSION,
                        "permission revoked", granted), Result.NEEDS_PERMISSION);
            }
            return new Outcome(this, Result.OK);
        }
        if (!consentGiven && !consent) {
            return new Outcome(this, Result.REFUSED);
        }
        if (schemaVersion > CURRENT_SCHEMA) {
            return new Outcome(stopped(Status.UPDATE_REQUIRED,
                    "record schema is newer than host", permissionGranted),
                    Result.UPDATE_REQUIRED);
        }
        if (!hostSatisfies(descriptor, host)) {
            return new Outcome(stopped(Status.UPDATE_REQUIRED,
                    "minHost is above host", permissionGranted), Result.UPDATE_REQUIRED);
        }

        boolean granted = permissionsGranted(descriptor, host);
        FeatureState optedIn = new FeatureState(id, true, false, true, granted,
                schemaVersion, Status.AVAILABLE, "");
        if (!capabilitiesSatisfied(descriptor, host)) {
            return new Outcome(optedIn.stopped(Status.DEGRADED,
                    "host capability missing", granted), Result.DEGRADED);
        }
        if (!granted) {
            return new Outcome(optedIn.stopped(Status.NEEDS_PERMISSION,
                    "permission not granted", false), Result.NEEDS_PERMISSION);
        }
        return new Outcome(new FeatureState(id, true, true, true, true, schemaVersion,
                Status.ENABLED, ""), Result.OK);
    }

    /** Turns a running or installed feature off; keeps install, consent, and data. */
    public Outcome disable() {
        if (!installed) {
            return new Outcome(this, Result.REFUSED);
        }
        if (!enabled && status == Status.DISABLED) {
            return new Outcome(this, Result.OK);
        }
        return new Outcome(new FeatureState(id, installed, false, consent,
                permissionGranted, schemaVersion, Status.DISABLED, "disabled by user"),
                Result.OK);
    }

    /**
     * Applies a system permission result. A denial stops a running feature and
     * retains its install, consent, and module data.
     */
    public Outcome permissionResult(FeatureCatalog.Descriptor descriptor, HostFacts host,
            boolean granted) {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(host, "host");
        if (!descriptor.id().equals(id)) {
            return new Outcome(this, Result.UNSUPPORTED);
        }
        FeatureState updated = new FeatureState(id, installed, enabled, consent,
                granted, schemaVersion, status, note);
        if (!granted) {
            if (enabled) {
                return new Outcome(updated.stopped(Status.NEEDS_PERMISSION,
                        "permission revoked", false), Result.DENIED);
            }
            return new Outcome(updated, Result.DENIED);
        }
        if (installed && consent && status == Status.NEEDS_PERMISSION) {
            // Revalidate every gate rather than trusting the callback alone.
            return updated.activate(descriptor, host, true);
        }
        return new Outcome(updated, Result.OK);
    }

    /** Marks a failure. Never deletes install, consent, permission, or module data. */
    public Outcome degrade(String reason) {
        if (!installed) {
            return new Outcome(this, Result.REFUSED);
        }
        return new Outcome(new FeatureState(id, installed, false, consent,
                permissionGranted, schemaVersion, Status.DEGRADED,
                reason == null ? "unspecified" : reason), Result.DEGRADED);
    }

    /** Returns a degraded feature to off without touching its data. */
    public Outcome rollback() {
        if (status != Status.DEGRADED) {
            return new Outcome(this, Result.REFUSED);
        }
        return new Outcome(new FeatureState(id, installed, false, consent,
                permissionGranted, schemaVersion, Status.DISABLED, "rolled back"),
                Result.OK);
    }

    /**
     * Reconciles a persisted record. Fails closed: a record may describe an
     * enabled feature, but it restarts only when install, consent, current
     * permission, host version, and capabilities all agree. Unknown ids and
     * unknown states never enable.
     */
    public Outcome restore(FeatureCatalog.Descriptor descriptor, HostFacts host) {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(host, "host");
        if (!descriptor.id().equals(id)) {
            return new Outcome(this, Result.UNSUPPORTED);
        }
        boolean granted = permissionsGranted(descriptor, host);
        FeatureState base = new FeatureState(id, installed, enabled, consent, granted,
                schemaVersion, status, note);

        if (schemaVersion > CURRENT_SCHEMA) {
            return new Outcome(base.stopped(Status.UPDATE_REQUIRED,
                    "record schema is newer than host", granted), Result.UPDATE_REQUIRED);
        }
        if (!hostSatisfies(descriptor, host)) {
            return new Outcome(base.stopped(Status.UPDATE_REQUIRED,
                    "minHost is above host", granted), Result.UPDATE_REQUIRED);
        }
        if (!capabilitiesSatisfied(descriptor, host)) {
            return new Outcome(base.stopped(Status.DEGRADED,
                    "host capability missing", granted), Result.DEGRADED);
        }
        if (!installed) {
            return new Outcome(base.stopped(Status.AVAILABLE,
                    "not installed; off", granted), Result.REFUSED);
        }
        if (!consent) {
            return new Outcome(base.stopped(Status.AVAILABLE,
                    "consent missing; off", granted), Result.REFUSED);
        }

        boolean waitingForPermission = enabled || status == Status.NEEDS_PERMISSION;
        if (waitingForPermission && !granted) {
            return new Outcome(base.stopped(Status.NEEDS_PERMISSION,
                    "permission not granted; off", false), Result.NEEDS_PERMISSION);
        }
        if (enabled) {
            if (status != Status.ENABLED) {
                Status safe = status == Status.AVAILABLE ? Status.AVAILABLE : Status.DISABLED;
                return new Outcome(base.stopped(safe,
                        "inconsistent record; off", granted), Result.REFUSED);
            }
            return new Outcome(new FeatureState(id, true, true, consent, granted,
                    schemaVersion, Status.ENABLED, "restored"), Result.OK);
        }
        return new Outcome(new FeatureState(id, true, false, consent, granted,
                schemaVersion, Status.DISABLED, "restored; off"), Result.OK);
    }

    private FeatureState stopped(Status newStatus, String newNote, boolean granted) {
        return new FeatureState(id, installed, false, consent, granted, schemaVersion,
                newStatus, newNote);
    }

    private static boolean permissionsGranted(FeatureCatalog.Descriptor descriptor,
            HostFacts host) {
        for (String permission : descriptor.permissions()) {
            if (!host.hasPermission(permission)) {
                return false;
            }
        }
        return true;
    }

    private static boolean capabilitiesSatisfied(FeatureCatalog.Descriptor descriptor,
            HostFacts host) {
        for (String capability : descriptor.capabilities()) {
            if (!host.supports(capability)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hostSatisfies(FeatureCatalog.Descriptor descriptor, HostFacts host) {
        try {
            return FeatureCatalog.compareVersions(descriptor.minHostVersion(),
                    host.version()) <= 0;
        } catch (RuntimeException invalidHostVersion) {
            return false;
        }
    }
}
