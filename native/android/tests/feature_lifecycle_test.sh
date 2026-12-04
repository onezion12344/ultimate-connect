#!/bin/bash
# JVM tests for the bundled-feature lifecycle core (slice 1).
#
# Pure host-side Java only: FeatureCatalog, FeatureState, FeatureStore. No
# Android SDK, no Gradle, no device, no network, no filesystem data, no module
# runtime. The three production sources are recompiled from source on every
# run, so the test always exercises the current state model.
#
# The tests deliberately hold module content outside the host: a fake module
# owns synthetic items, and disable/revoke/degrade/rollback must not touch it.
# Slice 1 has no destructive clear operation at all.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
mkdir -p "$T/ai/onezion/phoneclip"

echo "JDK: $(javac -version 2>&1)"

cat > "$T/ai/onezion/phoneclip/FeatureLifecycleTest.java" <<'JAVA'
package ai.onezion.phoneclip;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

public final class FeatureLifecycleTest {

    static final String MIC = "android.permission.RECORD_AUDIO";
    static final String NOTIF = "android.permission.POST_NOTIFICATIONS";
    static int pass;
    static int fail;

    public static void main(String[] args) {
        catalogTests();
        defaultTests();
        activateTests();
        permissionTests();
        disableTests();
        degradeTests();
        gateTests();
        restoreTests();
        scopeTests();

        System.out.println("RESULT: " + pass + " passed, " + fail + " failed");
        if (fail > 0) {
            System.exit(1);
        }
    }

    // ---------------------------------------------------------------- helpers

    static void check(String name, boolean ok) {
        (ok ? System.out : System.err).println((ok ? "PASS  " : "FAIL  ") + name);
        if (ok) {
            pass++;
        } else {
            fail++;
        }
    }

    static void eq(String name, Object expected, Object actual) {
        check(name + " (expected=" + expected + " actual=" + actual + ")",
                Objects.equals(expected, actual));
    }

    static void throwsIAE(String name, Runnable action) {
        boolean threw = false;
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            threw = true;
        } catch (RuntimeException other) {
            threw = false;
        }
        check(name, threw);
    }

    static void throwsNPE(String name, Runnable action) {
        boolean threw = false;
        try {
            action.run();
        } catch (NullPointerException expected) {
            threw = true;
        } catch (RuntimeException other) {
            threw = false;
        }
        check(name, threw);
    }

    static boolean unmodifiable(Runnable mutation) {
        try {
            mutation.run();
            return false;
        } catch (UnsupportedOperationException expected) {
            return true;
        }
    }

    static boolean hasDestructiveMethod(Class<?> type) {
        for (Method method : type.getDeclaredMethods()) {
            String name = method.getName().toLowerCase(Locale.ROOT);
            if (name.contains("clear") || name.contains("remove") || name.contains("delete")
                    || name.contains("wipe") || name.contains("erase")) {
                return true;
            }
        }
        return false;
    }

    static FeatureCatalog.Descriptor d(String id, String minHost,
            List<String> permissions, List<String> capabilities) {
        return new FeatureCatalog.Descriptor(id, "1.0.0", minHost, permissions, capabilities);
    }

    static final class FakeHost implements FeatureState.HostFacts {
        String version;
        final Set<String> granted = new HashSet<>();
        final Set<String> capabilities = new HashSet<>();
        int permissionQueries;

        FakeHost(String version) {
            this.version = version;
        }

        @Override
        public String version() {
            return version;
        }

        @Override
        public boolean hasPermission(String permission) {
            permissionQueries++;
            return granted.contains(permission);
        }

        @Override
        public boolean supports(String capability) {
            return capabilities.contains(capability);
        }
    }

    /** Synthetic module-owned content. The host never receives this object. */
    static final class FakeModuleData {
        final List<String> items = new ArrayList<>(List.of("keep-1", "keep-2"));
    }

    static final class Fixture {
        final FakeHost host = new FakeHost("1.4.31");
        final FeatureCatalog.Descriptor safe = d("demo.safe", "1.4.0", List.of(), List.of());
        final FeatureCatalog.Descriptor mic = d("demo.mic", "1.4.0", List.of(MIC), List.of());
        final FeatureCatalog.Descriptor future = d("demo.future", "9.9.9", List.of(), List.of());
        final FeatureCatalog.Descriptor gated = d("demo.gated", "1.4.0", List.of(), List.of("inference"));
        final FeatureCatalog catalog = FeatureCatalog.of(safe, mic, future, gated);
        final FeatureStore store = new FeatureStore(catalog, host);
    }

    // ---------------------------------------------------------------- catalog

    static void catalogTests() {
        FeatureCatalog.Descriptor safe = d("demo.safe", "1.4.0", List.of(), List.of());

        check("catalog: empty has zero features", FeatureCatalog.empty().size() == 0);
        check("catalog: empty descriptor list", FeatureCatalog.empty().descriptors().isEmpty());
        check("catalog: empty lookup is null", FeatureCatalog.empty().descriptor("demo.safe") == null);
        check("catalog: of() with no arguments is empty", FeatureCatalog.of().size() == 0);

        throwsIAE("catalog: duplicate id rejected", () -> FeatureCatalog.of(safe, safe));
        throwsIAE("catalog: uppercase id rejected",
                () -> d("Demo.Safe", "1.4.0", List.of(), List.of()));
        throwsIAE("catalog: dotless id rejected",
                () -> d("demosafe", "1.4.0", List.of(), List.of()));
        throwsIAE("catalog: two-part version rejected",
                () -> new FeatureCatalog.Descriptor(
                        "demo.x", "1.4", "1.4.0", List.of(), List.of()));
        throwsIAE("catalog: v-prefixed version rejected",
                () -> new FeatureCatalog.Descriptor(
                        "demo.x", "v1.4.0", "1.4.0", List.of(), List.of()));
        throwsIAE("catalog: invalid minHost rejected",
                () -> new FeatureCatalog.Descriptor(
                        "demo.x", "1.0.0", "1.4", List.of(), List.of()));
        throwsIAE("catalog: unknown permission rejected",
                () -> d("demo.x", "1.4.0",
                        List.of("android.permission.READ_SMS"), List.of()));
        throwsIAE("catalog: duplicate permission rejected",
                () -> d("demo.x", "1.4.0", List.of(MIC, MIC), List.of()));
        throwsIAE("catalog: invalid capability rejected",
                () -> d("demo.x", "1.4.0", List.of(), List.of("Bad Cap")));

        check("catalog: numeric compare 1.10.0 > 1.9.0",
                FeatureCatalog.compareVersions("1.10.0", "1.9.0") > 0);
        eq("catalog: equal versions compare 0", 0,
                FeatureCatalog.compareVersions("1.4.31", "1.4.31"));
        check("catalog: lower version compares negative",
                FeatureCatalog.compareVersions("1.4.9", "1.4.31") < 0);
        throwsIAE("catalog: compare rejects invalid version",
                () -> FeatureCatalog.compareVersions("1.4", "1.4.31"));

        check("catalog: valid id", FeatureCatalog.isValidId("demo.safe"));
        check("catalog: invalid id false", !FeatureCatalog.isValidId("Demo.Safe"));
        check("catalog: valid version", FeatureCatalog.isValidVersion("1.4.31"));
        check("catalog: invalid version false",
                !FeatureCatalog.isValidVersion("public-ip-abc123"));
        check("catalog: known permission true", FeatureCatalog.isKnownPermission(MIC));
        check("catalog: unknown permission false",
                !FeatureCatalog.isKnownPermission("android.permission.READ_SMS"));

        List<FeatureCatalog.Descriptor> mutable = new ArrayList<>();
        mutable.add(safe);
        FeatureCatalog copied = new FeatureCatalog(mutable);
        mutable.clear();
        check("catalog: copies caller list", copied.size() == 1);
        check("catalog: descriptors unmodifiable",
                unmodifiable(() -> copied.descriptors().add(safe)));
        check("catalog: permissions unmodifiable",
                unmodifiable(() -> copied.descriptor("demo.safe").permissions().add(MIC)));
    }

    // --------------------------------------------------------------- defaults

    static void defaultTests() {
        Fixture f = new Fixture();
        FeatureState s = f.store.state("demo.safe");

        check("default: not installed", !s.installed());
        check("default: not enabled", !s.enabled());
        check("default: no consent", !s.consent());
        check("default: no permission", !s.permissionGranted());
        eq("default: status available", FeatureState.Status.AVAILABLE, s.status());
        eq("default: schema current", FeatureState.CURRENT_SCHEMA, s.schemaVersion());
        eq("default: store enabled count", 0, f.store.enabledCount());
        eq("default: snapshot size", 4, f.store.snapshot().size());
        check("default: snapshot unmodifiable",
                unmodifiable(() -> f.store.snapshot().add(s)));

        check("default: status parse null", FeatureState.Status.AVAILABLE
                == FeatureState.Status.parse(null));
        check("default: status parse unknown", FeatureState.Status.AVAILABLE
                == FeatureState.Status.parse("FUTURE_STATE"));
        check("default: status parse lowercase", FeatureState.Status.AVAILABLE
                == FeatureState.Status.parse("enabled"));
        eq("default: status parse known", FeatureState.Status.ENABLED,
                FeatureState.Status.parse("ENABLED"));
    }

    // --------------------------------------------------------------- activate

    static void activateTests() {
        Fixture f = new Fixture();
        eq("activate: safe OK", FeatureState.Result.OK, f.store.activate("demo.safe", true));
        FeatureState s = f.store.state("demo.safe");
        check("activate: installed", s.installed());
        check("activate: enabled", s.enabled());
        check("activate: consent", s.consent());
        check("activate: no permissions means granted", s.permissionGranted());
        eq("activate: status enabled", FeatureState.Status.ENABLED, s.status());
        eq("activate: enabled count", 1, f.store.enabledCount());
        eq("activate: permission-free makes no permission query",
                0, f.host.permissionQueries);
        eq("activate: second call OK", FeatureState.Result.OK,
                f.store.activate("demo.safe", false));
        check("activate: still enabled", f.store.state("demo.safe").enabled());
        check("activate: other feature off", !f.store.state("demo.mic").enabled());
        check("activate: other feature not installed", !f.store.state("demo.mic").installed());

        Fixture g = new Fixture();
        eq("activate: no consent refused", FeatureState.Result.REFUSED,
                g.store.activate("demo.safe", false));
        FeatureState refused = g.store.state("demo.safe");
        check("activate: refusal off and not installed",
                !refused.enabled() && !refused.installed() && !refused.consent());
        eq("activate: refusal status available",
                FeatureState.Status.AVAILABLE, refused.status());

        Fixture h = new Fixture();
        h.store.activate("demo.safe", true);
        h.store.disable("demo.safe");
        FeatureState disabled = h.store.state("demo.safe");
        check("activate: disable retains consent and install",
                disabled.consent() && disabled.installed());
        eq("activate: re-enable with prior consent", FeatureState.Result.OK,
                h.store.activate("demo.safe", false));
        check("activate: re-enabled", h.store.state("demo.safe").enabled());
    }

    // ------------------------------------------------------------- permission

    static void permissionTests() {
        Fixture f = new Fixture();
        eq("permission: activate denied", FeatureState.Result.NEEDS_PERMISSION,
                f.store.activate("demo.mic", true));
        FeatureState s = f.store.state("demo.mic");
        check("permission: needs-permission installed and consented",
                s.installed() && s.consent());
        check("permission: needs-permission off and flag false",
                !s.enabled() && !s.permissionGranted());
        eq("permission: needs-permission status",
                FeatureState.Status.NEEDS_PERMISSION, s.status());
        check("permission: host was queried", f.host.permissionQueries > 0);

        Fixture g = new Fixture();
        g.host.granted.add(MIC);
        eq("permission: grant while available OK", FeatureState.Result.OK,
                g.store.recordPermissionResult("demo.mic", true));
        FeatureState available = g.store.state("demo.mic");
        check("permission: grant does not install or enable",
                !available.installed() && !available.enabled());
        eq("permission: grant leaves available",
                FeatureState.Status.AVAILABLE, available.status());
        check("permission: grant flag recorded", available.permissionGranted());

        f.host.granted.add(MIC);
        eq("permission: grant after denial re-enables", FeatureState.Result.OK,
                f.store.recordPermissionResult("demo.mic", true));
        FeatureState enabled = f.store.state("demo.mic");
        check("permission: re-enabled with flag",
                enabled.enabled() && enabled.permissionGranted());
        eq("permission: re-enabled status", FeatureState.Status.ENABLED, enabled.status());

        Fixture h = new Fixture();
        h.store.activate("demo.mic", true);
        eq("permission: callback without host grant stays blocked",
                FeatureState.Result.NEEDS_PERMISSION,
                h.store.recordPermissionResult("demo.mic", true));
        FeatureState blocked = h.store.state("demo.mic");
        check("permission: callback without host grant off",
                !blocked.enabled() && !blocked.permissionGranted());
        eq("permission: callback without host grant status",
                FeatureState.Status.NEEDS_PERMISSION, blocked.status());

        FakeModuleData data = new FakeModuleData();
        f.host.granted.remove(MIC);
        eq("permission: revoke result denied", FeatureState.Result.DENIED,
                f.store.recordPermissionResult("demo.mic", false));
        FeatureState revoked = f.store.state("demo.mic");
        check("permission: revoke off", !revoked.enabled());
        eq("permission: revoke status",
                FeatureState.Status.NEEDS_PERMISSION, revoked.status());
        check("permission: revoke retains install and consent",
                revoked.installed() && revoked.consent());
        check("permission: revoke clears permission flag", !revoked.permissionGranted());
        check("permission: revoke retains module data",
                data.items.equals(List.of("keep-1", "keep-2")));

        eq("permission: repeated revoke denied", FeatureState.Result.DENIED,
                f.store.recordPermissionResult("demo.mic", false));
        FeatureState revokedAgain = f.store.state("demo.mic");
        check("permission: repeated revoke stays off and installed",
                !revokedAgain.enabled() && revokedAgain.installed());
        eq("permission: repeated revoke status",
                FeatureState.Status.NEEDS_PERMISSION, revokedAgain.status());

        f.host.granted.add(MIC);
        eq("permission: re-grant after revoke", FeatureState.Result.OK,
                f.store.recordPermissionResult("demo.mic", true));
        check("permission: re-grant enabled", f.store.state("demo.mic").enabled());
    }

    // ---------------------------------------------------------------- disable

    static void disableTests() {
        Fixture f = new Fixture();
        f.store.activate("demo.safe", true);
        FakeModuleData data = new FakeModuleData();
        eq("disable: OK", FeatureState.Result.OK, f.store.disable("demo.safe"));
        FeatureState s = f.store.state("demo.safe");
        check("disable: off", !s.enabled());
        eq("disable: status", FeatureState.Status.DISABLED, s.status());
        check("disable: retains install, consent, permission flag",
                s.installed() && s.consent() && s.permissionGranted());
        check("disable: retains module data",
                data.items.equals(List.of("keep-1", "keep-2")));

        Fixture g = new Fixture();
        eq("disable: available refused", FeatureState.Result.REFUSED,
                g.store.disable("demo.safe"));

        Fixture h = new Fixture();
        h.store.activate("demo.mic", true);
        eq("disable: needs-permission can be disabled", FeatureState.Result.OK,
                h.store.disable("demo.mic"));
        eq("disable: needs-permission status disabled",
                FeatureState.Status.DISABLED, h.store.state("demo.mic").status());
    }

    // ---------------------------------------------------------------- degrade

    static void degradeTests() {
        Fixture f = new Fixture();
        f.store.activate("demo.safe", true);
        FakeModuleData data = new FakeModuleData();
        eq("degrade: result", FeatureState.Result.DEGRADED,
                f.store.degrade("demo.safe", "start failed"));
        FeatureState s = f.store.state("demo.safe");
        check("degrade: off", !s.enabled());
        eq("degrade: status", FeatureState.Status.DEGRADED, s.status());
        check("degrade: retains install and consent", s.installed() && s.consent());
        check("degrade: retains module data",
                data.items.equals(List.of("keep-1", "keep-2")));

        eq("degrade: rollback OK", FeatureState.Result.OK, f.store.rollback("demo.safe"));
        FeatureState rolled = f.store.state("demo.safe");
        check("degrade: rollback off", !rolled.enabled());
        eq("degrade: rollback status", FeatureState.Status.DISABLED, rolled.status());
        check("degrade: rollback retains install and consent",
                rolled.installed() && rolled.consent());
        check("degrade: rollback retains module data",
                data.items.equals(List.of("keep-1", "keep-2")));
        eq("degrade: rollback from non-degraded refused", FeatureState.Result.REFUSED,
                f.store.rollback("demo.safe"));
        eq("degrade: re-activate after rollback", FeatureState.Result.OK,
                f.store.activate("demo.safe", false));
        check("degrade: re-enabled after rollback", f.store.state("demo.safe").enabled());

        Fixture g = new Fixture();
        eq("degrade: uninstalled refused", FeatureState.Result.REFUSED,
                g.store.degrade("demo.safe", "x"));
        eq("degrade: rollback uninstalled refused", FeatureState.Result.REFUSED,
                g.store.rollback("demo.safe"));
    }

    // ------------------------------------------------------------------ gates

    static void gateTests() {
        Fixture f = new Fixture();
        eq("gate: future minHost", FeatureState.Result.UPDATE_REQUIRED,
                f.store.activate("demo.future", true));
        FeatureState future = f.store.state("demo.future");
        check("gate: future off", !future.enabled());
        eq("gate: future status", FeatureState.Status.UPDATE_REQUIRED, future.status());
        check("gate: future not installed or consented",
                !future.installed() && !future.consent());

        Fixture g = new Fixture();
        g.host.version = "not-a-version";
        eq("gate: invalid host version", FeatureState.Result.UPDATE_REQUIRED,
                g.store.activate("demo.safe", true));
        check("gate: invalid host version off", !g.store.state("demo.safe").enabled());

        Fixture h = new Fixture();
        h.host.version = "1.4.0";
        eq("gate: exact minHost accepted", FeatureState.Result.OK,
                h.store.activate("demo.safe", true));
        check("gate: exact minHost enabled", h.store.state("demo.safe").enabled());

        Fixture i = new Fixture();
        i.host.version = "1.3.99";
        eq("gate: lower host version blocked", FeatureState.Result.UPDATE_REQUIRED,
                i.store.activate("demo.mic", true));
        check("gate: lower host version off", !i.store.state("demo.mic").enabled());

        Fixture j = new Fixture();
        eq("gate: missing capability degrades", FeatureState.Result.DEGRADED,
                j.store.activate("demo.gated", true));
        FeatureState gated = j.store.state("demo.gated");
        check("gate: capability off", !gated.enabled());
        check("gate: capability opted in", gated.installed() && gated.consent());
        eq("gate: capability status", FeatureState.Status.DEGRADED, gated.status());
        j.host.capabilities.add("inference");
        eq("gate: capability restored activates", FeatureState.Result.OK,
                j.store.activate("demo.gated", false));
        check("gate: capability restored enabled", j.store.state("demo.gated").enabled());
    }

    // ---------------------------------------------------------------- restore

    static void restoreTests() {
        Fixture source = new Fixture();
        source.store.activate("demo.safe", true);
        FeatureState saved = source.store.state("demo.safe");

        Fixture target = new Fixture();
        eq("restore: round-trip OK", FeatureState.Result.OK, target.store.restore(saved));
        FeatureState restored = target.store.state("demo.safe");
        check("restore: enabled, installed, consented",
                restored.enabled() && restored.installed() && restored.consent());
        eq("restore: status", FeatureState.Status.ENABLED, restored.status());
        check("restore: permission refreshed", restored.permissionGranted());
        eq("restore: enabled count", 1, target.store.enabledCount());
        eq("restore: repeated OK", FeatureState.Result.OK, target.store.restore(saved));
        eq("restore: repeated count", 1, target.store.enabledCount());

        FeatureState noConsent = FeatureState.of("demo.safe", true, true, false, true,
                FeatureState.CURRENT_SCHEMA, FeatureState.Status.ENABLED, "");
        Fixture missingConsent = new Fixture();
        FakeModuleData data = new FakeModuleData();
        eq("restore: missing consent refused", FeatureState.Result.REFUSED,
                missingConsent.store.restore(noConsent));
        FeatureState off = missingConsent.store.state("demo.safe");
        check("restore: missing consent off", !off.enabled());
        eq("restore: missing consent status", FeatureState.Status.AVAILABLE, off.status());
        check("restore: missing consent keeps install flag", off.installed());
        check("restore: missing consent keeps consent false", !off.consent());
        check("restore: missing consent keeps module data",
                data.items.equals(List.of("keep-1", "keep-2")));

        FeatureState notInstalled = FeatureState.of("demo.safe", false, true, true, true,
                FeatureState.CURRENT_SCHEMA, FeatureState.Status.ENABLED, "");
        Fixture missingInstall = new Fixture();
        eq("restore: enabled-without-install refused", FeatureState.Result.REFUSED,
                missingInstall.store.restore(notInstalled));
        check("restore: enabled-without-install off",
                !missingInstall.store.state("demo.safe").enabled());
        eq("restore: enabled-without-install status", FeatureState.Status.AVAILABLE,
                missingInstall.store.state("demo.safe").status());

        FeatureState stalePermission = FeatureState.of("demo.mic", true, true, true, true,
                FeatureState.CURRENT_SCHEMA, FeatureState.Status.ENABLED, "");
        Fixture revokedHost = new Fixture();
        eq("restore: current permission wins", FeatureState.Result.NEEDS_PERMISSION,
                revokedHost.store.restore(stalePermission));
        FeatureState revoked = revokedHost.store.state("demo.mic");
        check("restore: current permission keeps off and flag false",
                !revoked.enabled() && !revoked.permissionGranted());
        eq("restore: current permission status",
                FeatureState.Status.NEEDS_PERMISSION, revoked.status());

        FeatureState safeEnabled = FeatureState.of("demo.safe", true, true, true, true,
                FeatureState.CURRENT_SCHEMA, FeatureState.Status.ENABLED, "");
        Fixture oldHost = new Fixture();
        oldHost.host.version = "1.0.0";
        eq("restore: old host update required", FeatureState.Result.UPDATE_REQUIRED,
                oldHost.store.restore(safeEnabled));
        check("restore: old host off", !oldHost.store.state("demo.safe").enabled());
        eq("restore: old host status", FeatureState.Status.UPDATE_REQUIRED,
                oldHost.store.state("demo.safe").status());

        FeatureState gatedEnabled = FeatureState.of("demo.gated", true, true, true, true,
                FeatureState.CURRENT_SCHEMA, FeatureState.Status.ENABLED, "");
        Fixture noCapability = new Fixture();
        eq("restore: missing capability degrades", FeatureState.Result.DEGRADED,
                noCapability.store.restore(gatedEnabled));
        check("restore: missing capability off",
                !noCapability.store.state("demo.gated").enabled());
        eq("restore: missing capability status", FeatureState.Status.DEGRADED,
                noCapability.store.state("demo.gated").status());

        FeatureState newer = FeatureState.of("demo.safe", true, true, true, true,
                99, FeatureState.Status.ENABLED, "");
        Fixture newerTarget = new Fixture();
        eq("restore: newer schema update required", FeatureState.Result.UPDATE_REQUIRED,
                newerTarget.store.restore(newer));
        check("restore: newer schema off",
                !newerTarget.store.state("demo.safe").enabled());
        eq("restore: newer schema status", FeatureState.Status.UPDATE_REQUIRED,
                newerTarget.store.state("demo.safe").status());

        FeatureState unknownId = FeatureState.of("demo.unknown", true, true, true, true,
                FeatureState.CURRENT_SCHEMA, FeatureState.Status.ENABLED, "");
        Fixture unknownTarget = new Fixture();
        eq("restore: unknown id unsupported", FeatureState.Result.UNSUPPORTED,
                unknownTarget.store.restore(unknownId));
        check("restore: unknown id not stored", unknownTarget.store.state("demo.unknown") == null);
        eq("restore: null refused", FeatureState.Result.REFUSED,
                unknownTarget.store.restore(null));

        FeatureState disabledMic = FeatureState.of("demo.mic", true, false, true, false,
                FeatureState.CURRENT_SCHEMA, FeatureState.Status.DISABLED, "");
        Fixture grantedHost = new Fixture();
        grantedHost.host.granted.add(MIC);
        eq("restore: disabled stays disabled", FeatureState.Result.OK,
                grantedHost.store.restore(disabledMic));
        FeatureState stayedDisabled = grantedHost.store.state("demo.mic");
        check("restore: disabled not restarted", !stayedDisabled.enabled());
        eq("restore: disabled status", FeatureState.Status.DISABLED, stayedDisabled.status());
        check("restore: disabled permission refreshed", stayedDisabled.permissionGranted());

        FeatureState unknownStatus = FeatureState.of("demo.safe", true, true, true, true,
                FeatureState.CURRENT_SCHEMA, FeatureState.Status.parse("FUTURE_STATE"), "");
        Fixture unknownStatusTarget = new Fixture();
        eq("restore: unknown status refused", FeatureState.Result.REFUSED,
                unknownStatusTarget.store.restore(unknownStatus));
        check("restore: unknown status off",
                !unknownStatusTarget.store.state("demo.safe").enabled());
        eq("restore: unknown status available", FeatureState.Status.AVAILABLE,
                unknownStatusTarget.store.state("demo.safe").status());

        FeatureState enabledFlagOff = FeatureState.of("demo.safe", true, false, true, true,
                FeatureState.CURRENT_SCHEMA, FeatureState.Status.ENABLED, "");
        Fixture enabledFlagOffTarget = new Fixture();
        eq("restore: status-enabled-flag-off OK", FeatureState.Result.OK,
                enabledFlagOffTarget.store.restore(enabledFlagOff));
        check("restore: status-enabled-flag-off off",
                !enabledFlagOffTarget.store.state("demo.safe").enabled());
        eq("restore: status-enabled-flag-off disabled", FeatureState.Status.DISABLED,
                enabledFlagOffTarget.store.state("demo.safe").status());

        FeatureState inconsistentEnabled = FeatureState.of("demo.safe", true, true, true, true,
                FeatureState.CURRENT_SCHEMA, FeatureState.Status.DISABLED, "");
        Fixture inconsistentTarget = new Fixture();
        eq("restore: enabled-flag-inconsistent refused", FeatureState.Result.REFUSED,
                inconsistentTarget.store.restore(inconsistentEnabled));
        check("restore: enabled-flag-inconsistent off",
                !inconsistentTarget.store.state("demo.safe").enabled());
        eq("restore: enabled-flag-inconsistent status", FeatureState.Status.DISABLED,
                inconsistentTarget.store.state("demo.safe").status());

        FeatureState waiting = FeatureState.of("demo.mic", true, false, true, false,
                FeatureState.CURRENT_SCHEMA, FeatureState.Status.NEEDS_PERMISSION, "");
        Fixture missingPermissionHost = new Fixture();
        eq("restore: waiting permission stays blocked", FeatureState.Result.NEEDS_PERMISSION,
                missingPermissionHost.store.restore(waiting));
        check("restore: waiting permission off",
                !missingPermissionHost.store.state("demo.mic").enabled());
        eq("restore: waiting permission status", FeatureState.Status.NEEDS_PERMISSION,
                missingPermissionHost.store.state("demo.mic").status());

        Fixture nowGrantedHost = new Fixture();
        nowGrantedHost.host.granted.add(MIC);
        eq("restore: waiting permission now granted stays off", FeatureState.Result.OK,
                nowGrantedHost.store.restore(waiting));
        check("restore: waiting permission now granted off",
                !nowGrantedHost.store.state("demo.mic").enabled());
        eq("restore: waiting permission now granted disabled", FeatureState.Status.DISABLED,
                nowGrantedHost.store.state("demo.mic").status());
    }

    // ------------------------------------------------------------------ scope

    static void scopeTests() {
        Set<String> statuses = new TreeSet<>();
        for (FeatureState.Status s : FeatureState.Status.values()) {
            statuses.add(s.name());
        }
        eq("scope: no destructive status",
                "[AVAILABLE, DEGRADED, DISABLED, ENABLED, NEEDS_PERMISSION, UPDATE_REQUIRED]",
                statuses.toString());

        Set<String> results = new TreeSet<>();
        for (FeatureState.Result r : FeatureState.Result.values()) {
            results.add(r.name());
        }
        check("scope: no destructive result",
                !results.contains("CLEARED") && !results.contains("DATA_REMOVED"));

        Set<String> fields = new TreeSet<>();
        for (Field field : FeatureState.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !field.isSynthetic()) {
                fields.add(field.getName());
            }
        }
        eq("scope: host state holds lifecycle fields only",
                "[consent, enabled, id, installed, note, permissionGranted, schemaVersion, status]",
                fields.toString());

        check("scope: store has no clear/remove/delete",
                !hasDestructiveMethod(FeatureStore.class));
        check("scope: state has no clear/remove/delete",
                !hasDestructiveMethod(FeatureState.class));
        check("scope: catalog has no clear/remove/delete",
                !hasDestructiveMethod(FeatureCatalog.class));

        throwsIAE("scope: invalid record id rejected",
                () -> FeatureState.of("Bad", false, false, false, false, 1,
                        FeatureState.Status.AVAILABLE, ""));
        throwsIAE("scope: negative schema rejected",
                () -> FeatureState.of("demo.safe", false, false, false, false, -1,
                        FeatureState.Status.AVAILABLE, ""));
        throwsIAE("scope: null status rejected",
                () -> FeatureState.of("demo.safe", false, false, false, false, 1, null, ""));
        throwsNPE("scope: null catalog rejected",
                () -> new FeatureStore(null, new FakeHost("1.4.31")));
        throwsNPE("scope: null host rejected",
                () -> new FeatureStore(FeatureCatalog.empty(), null));

        Fixture f = new Fixture();
        eq("scope: activate unknown unsupported", FeatureState.Result.UNSUPPORTED,
                f.store.activate("demo.missing", true));
        eq("scope: disable unknown unsupported", FeatureState.Result.UNSUPPORTED,
                f.store.disable("demo.missing"));
        eq("scope: degrade unknown unsupported", FeatureState.Result.UNSUPPORTED,
                f.store.degrade("demo.missing", "x"));
        eq("scope: rollback unknown unsupported", FeatureState.Result.UNSUPPORTED,
                f.store.rollback("demo.missing"));
        eq("scope: permission unknown unsupported", FeatureState.Result.UNSUPPORTED,
                f.store.recordPermissionResult("demo.missing", true));
        check("scope: unknown state null", f.store.state("demo.missing") == null);
    }
}
JAVA

javac --release 17 -Xlint:all -Werror -d "$T" \
  "$ROOT/src/ai/onezion/phoneclip/FeatureCatalog.java" \
  "$ROOT/src/ai/onezion/phoneclip/FeatureState.java" \
  "$ROOT/src/ai/onezion/phoneclip/FeatureStore.java" \
  "$T/ai/onezion/phoneclip/FeatureLifecycleTest.java"

java -cp "$T" ai.onezion.phoneclip.FeatureLifecycleTest
