package ai.onezion.phoneclip;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Host-owned catalog of the features compiled into this APK.
 *
 * <p>Slice 1: data and validation only. A descriptor cannot name a class,
 * package, path, or executable action, so there is nothing here for the host
 * to load dynamically. Feature code stays bundled; install is a state change,
 * never a download.
 *
 * <p>No Android imports. This file is plain Java so the lifecycle rules can be
 * exercised on a JVM without a device.
 */
public final class FeatureCatalog {

    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9]*(\\.[a-z0-9]+)+");
    private static final Pattern VERSION =
            Pattern.compile("(0|[1-9]\\d{0,8})\\.(0|[1-9]\\d{0,8})\\.(0|[1-9]\\d{0,8})");
    private static final Pattern CAPABILITY = Pattern.compile("[a-z][a-z0-9-]{0,31}");

    /**
     * Permission strings a bundled feature may declare. The host validates
     * against this set so a descriptor cannot smuggle in an undeclared or
     * misspelled permission. Extending the set is a reviewed host change.
     */
    private static final List<String> KNOWN_PERMISSIONS = Arrays.asList(
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.RECORD_AUDIO",
            "android.permission.BODY_SENSORS",
            "android.permission.ACTIVITY_RECOGNITION",
            "android.permission.PACKAGE_USAGE_STATS",
            "android.permission.SYSTEM_ALERT_WINDOW");

    /** Metadata for one compile-time bundled feature. Immutable. */
    public static final class Descriptor {

        private final String id;
        private final String version;
        private final String minHostVersion;
        private final List<String> permissions;
        private final List<String> capabilities;

        public Descriptor(String id, String version, String minHostVersion,
                List<String> permissions, List<String> capabilities) {
            this.id = requireId(id, "feature id");
            this.version = requireVersion(version, "feature version");
            this.minHostVersion = requireVersion(minHostVersion, "min host version");

            Objects.requireNonNull(permissions, "permissions");
            LinkedHashSet<String> uniquePermissions = new LinkedHashSet<>();
            for (String permission : permissions) {
                if (!isKnownPermission(permission)) {
                    throw new IllegalArgumentException("unknown permission: " + permission);
                }
                if (!uniquePermissions.add(permission)) {
                    throw new IllegalArgumentException("duplicate permission: " + permission);
                }
            }
            this.permissions = Collections.unmodifiableList(new ArrayList<>(uniquePermissions));

            Objects.requireNonNull(capabilities, "capabilities");
            LinkedHashSet<String> uniqueCapabilities = new LinkedHashSet<>();
            for (String capability : capabilities) {
                if (capability == null || !CAPABILITY.matcher(capability).matches()) {
                    throw new IllegalArgumentException("invalid capability: " + capability);
                }
                if (!uniqueCapabilities.add(capability)) {
                    throw new IllegalArgumentException("duplicate capability: " + capability);
                }
            }
            this.capabilities = Collections.unmodifiableList(new ArrayList<>(uniqueCapabilities));
        }

        public String id() {
            return id;
        }

        public String version() {
            return version;
        }

        public String minHostVersion() {
            return minHostVersion;
        }

        public List<String> permissions() {
            return permissions;
        }

        public List<String> capabilities() {
            return capabilities;
        }
    }

    private final Map<String, Descriptor> byId;
    private final List<Descriptor> ordered;

    public FeatureCatalog(List<Descriptor> descriptors) {
        Objects.requireNonNull(descriptors, "descriptors");
        LinkedHashMap<String, Descriptor> map = new LinkedHashMap<>();
        for (Descriptor descriptor : descriptors) {
            Objects.requireNonNull(descriptor, "descriptor");
            if (map.put(descriptor.id(), descriptor) != null) {
                throw new IllegalArgumentException("duplicate descriptor: " + descriptor.id());
            }
        }
        this.byId = Collections.unmodifiableMap(map);
        this.ordered = Collections.unmodifiableList(new ArrayList<>(map.values()));
    }

    /** A host with no bundled features is valid and fully usable. */
    public static FeatureCatalog empty() {
        return new FeatureCatalog(Collections.emptyList());
    }

    public static FeatureCatalog of(Descriptor... descriptors) {
        return new FeatureCatalog(Arrays.asList(descriptors));
    }

    /** Returns the descriptor, or {@code null} for an unknown id. */
    public Descriptor descriptor(String id) {
        return byId.get(id);
    }

    public List<Descriptor> descriptors() {
        return ordered;
    }

    public int size() {
        return ordered.size();
    }

    public static boolean isValidId(String value) {
        return value != null && ID.matcher(value).matches();
    }

    public static boolean isValidVersion(String value) {
        return value != null && VERSION.matcher(value).matches();
    }

    public static boolean isKnownPermission(String value) {
        return value != null && KNOWN_PERMISSIONS.contains(value);
    }

    /**
     * Compares strict {@code major.minor.patch} versions.
     *
     * @throws IllegalArgumentException when either side is not a valid version
     */
    public static int compareVersions(String left, String right) {
        int[] a = parseVersion(left);
        int[] b = parseVersion(right);
        for (int i = 0; i < a.length; i++) {
            int compared = Integer.compare(a[i], b[i]);
            if (compared != 0) {
                return compared;
            }
        }
        return 0;
    }

    private static int[] parseVersion(String value) {
        if (!isValidVersion(value)) {
            throw new IllegalArgumentException("invalid version: " + value);
        }
        String[] parts = value.split("\\.");
        return new int[] {
            Integer.parseInt(parts[0]),
            Integer.parseInt(parts[1]),
            Integer.parseInt(parts[2])
        };
    }

    private static String requireId(String value, String label) {
        if (!isValidId(value)) {
            throw new IllegalArgumentException("invalid " + label + ": " + value);
        }
        return value;
    }

    private static String requireVersion(String value, String label) {
        if (!isValidVersion(value)) {
            throw new IllegalArgumentException("invalid " + label + ": " + value);
        }
        return value;
    }
}
