package ai.onezion.phoneclip;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Host-owned in-memory lifecycle store for bundled features.
 *
 * <p>Platform adapters load and save the lifecycle records. The store tracks
 * install, enable, consent, permission, schema, and status independently of
 * module data.
 */
public final class FeatureStore {

    private final FeatureCatalog catalog;
    private final FeatureState.HostFacts host;
    private final Map<String, FeatureState> states = new LinkedHashMap<>();

    public FeatureStore(FeatureCatalog catalog, FeatureState.HostFacts host) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.host = Objects.requireNonNull(host, "host");
        for (FeatureCatalog.Descriptor descriptor : catalog.descriptors()) {
            states.put(descriptor.id(), FeatureState.initial(descriptor.id()));
        }
    }

    public FeatureState.Result activate(String id, boolean consentGiven) {
        FeatureState current = states.get(id);
        FeatureCatalog.Descriptor descriptor = catalog.descriptor(id);
        if (current == null || descriptor == null) {
            return FeatureState.Result.UNSUPPORTED;
        }
        FeatureState.Outcome outcome = current.activate(descriptor, host, consentGiven);
        states.put(id, outcome.state());
        return outcome.result();
    }

    public FeatureState.Result disable(String id) {
        FeatureState current = states.get(id);
        if (current == null) {
            return FeatureState.Result.UNSUPPORTED;
        }
        FeatureState.Outcome outcome = current.disable();
        states.put(id, outcome.state());
        return outcome.result();
    }

    public FeatureState.Result recordPermissionResult(String id, boolean granted) {
        FeatureState current = states.get(id);
        FeatureCatalog.Descriptor descriptor = catalog.descriptor(id);
        if (current == null || descriptor == null) {
            return FeatureState.Result.UNSUPPORTED;
        }
        FeatureState.Outcome outcome =
                current.permissionResult(descriptor, host, granted);
        states.put(id, outcome.state());
        return outcome.result();
    }

    public FeatureState.Result degrade(String id, String reason) {
        FeatureState current = states.get(id);
        if (current == null) {
            return FeatureState.Result.UNSUPPORTED;
        }
        FeatureState.Outcome outcome = current.degrade(reason);
        states.put(id, outcome.state());
        return outcome.result();
    }

    public FeatureState.Result rollback(String id) {
        FeatureState current = states.get(id);
        if (current == null) {
            return FeatureState.Result.UNSUPPORTED;
        }
        FeatureState.Outcome outcome = current.rollback();
        states.put(id, outcome.state());
        return outcome.result();
    }

    /**
     * Reconciles one persisted record. Unknown ids are ignored; a record is
     * never enabled without install, consent, and current permission.
     */
    public FeatureState.Result restore(FeatureState persisted) {
        if (persisted == null) {
            return FeatureState.Result.REFUSED;
        }
        FeatureCatalog.Descriptor descriptor = catalog.descriptor(persisted.id());
        FeatureState current = states.get(persisted.id());
        if (descriptor == null || current == null) {
            return FeatureState.Result.UNSUPPORTED;
        }
        FeatureState.Outcome outcome = persisted.restore(descriptor, host);
        states.put(persisted.id(), outcome.state());
        return outcome.result();
    }

    /** Returns the record, or {@code null} for an unknown id. */
    public FeatureState state(String id) {
        return states.get(id);
    }

    /** Unknown ids read as off rather than throwing. */
    public FeatureState.Status status(String id) {
        FeatureState state = states.get(id);
        return state == null ? FeatureState.Status.AVAILABLE : state.status();
    }

    /** Immutable snapshot in catalog order. */
    public List<FeatureState> snapshot() {
        return Collections.unmodifiableList(new ArrayList<>(states.values()));
    }

    public int enabledCount() {
        int count = 0;
        for (FeatureState state : states.values()) {
            if (state.enabled()) {
                count++;
            }
        }
        return count;
    }

    public FeatureCatalog catalog() {
        return catalog;
    }

    public FeatureState.HostFacts host() {
        return host;
    }
}
