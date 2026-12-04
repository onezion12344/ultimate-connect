#!/bin/bash
# JVM tests for the ShortCuts app-button plugin state facade.
#
# The pure storage/facade core is recompiled from source on every run. All
# persistence tests use the real two-file adapter in a private temp directory:
# no SharedPreferences, no Gradle, no ADB, no device, no app install, no
# network, no pasteboard, no permissions, and no real app data.
#
# The test is written first: a missing ShortcutStore/ShortcutPlugin source is
# a red run, not a reason to weaken a check.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
JAVAC="${JAVAC:-javac}"
JAVA="${JAVA:-java}"
SRC="$ROOT/src/ai/onezion/phoneclip"

command -v "$JAVAC" >/dev/null 2>&1 || { echo "javac not found"; exit 1; }
command -v "$JAVA" >/dev/null 2>&1 || { echo "java not found"; exit 1; }

JAR=$(ls /opt/homebrew/share/android-commandlinetools/platforms/android-*/android.jar 2>/dev/null | tail -1)
[ -n "$JAR" ] || { echo "android.jar not found"; exit 1; }

T="$(mktemp -d "${TMPDIR:-/tmp}/shortcut-plugin.XXXXXX")"
trap 'rm -rf "$T"' EXIT HUP INT TERM
mkdir -p "$T/classes" "$T/plugin-classes" "$T/data"

pass=0
fail=0

check() {
    local name="$1" ok="$2" detail="${3:-}"
    if [ "$ok" = "1" ]; then
        echo "PASS  $name"
        pass=$((pass + 1))
    else
        echo "FAIL  $name${detail:+  ($detail)}"
        fail=$((fail + 1))
    fi
}

cat > "$T/ShortcutPluginStoreTest.java" <<'JAVA'
package ai.onezion.phoneclip;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/**
 * Host-only tests for ShortcutStore over the real two-file adapter. Every
 * case uses a fresh private directory; no Android class or app data is read.
 */
public final class ShortcutPluginStoreTest {

    static final String ID = "shortcuts.appbutton";
    static final FeatureCatalog.Descriptor DESCRIPTOR = new FeatureCatalog.Descriptor(
            ID, "1.0.0", "0.0.0", List.of(), List.of());
    static final FeatureCatalog.Descriptor PERMISSIONED = new FeatureCatalog.Descriptor(
            ID, "1.0.0", "0.0.0",
            List.of("android.permission.POST_NOTIFICATIONS"), List.of());

    static File base;
    static int pass;
    static int fail;

    public static void main(String[] args) {
        if (args.length != 1) {
            throw new IllegalArgumentException("base directory required");
        }
        base = new File(args[0]);
        defaultsAndRestart();
        receiptsRetentionAndClear();
        invalidAndFutureStorage();
        writeFailures();
        receiptShapeAndBounds();
        namespaceSeparation();
        hostFactsScope();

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

    static File dir(String name) {
        File dir = new File(base, name);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IllegalStateException("cannot create " + dir);
        }
        return dir;
    }

    static File lifecycle(File dir) {
        return new File(dir, ShortcutStore.LIFECYCLE_STORE);
    }

    static File receipt(File dir) {
        return new File(dir, ShortcutStore.RECEIPT_STORE);
    }

    static ShortcutStore store(File dir) {
        return store(dir, DESCRIPTOR, new Host());
    }

    static ShortcutStore store(File dir, FeatureCatalog.Descriptor descriptor, Host host) {
        return new ShortcutStore(descriptor, host, lifecycle(dir), receipt(dir));
    }

    static void writeText(File file, String text) {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new IllegalStateException("cannot write " + file, failure);
        }
    }

    static String readText(File file) {
        if (!file.isFile()) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            return null;
        }
    }

    static String record(String... lines) {
        return String.join("\n", lines) + "\n";
    }

    static void plantTempBlocker(File target) {
        File temp = ShortcutStore.tempFile(target);
        if (!temp.isDirectory() && !temp.mkdirs()) {
            throw new IllegalStateException("cannot create " + temp);
        }
        writeText(new File(temp, "blocker"), "x");
    }

    static void removeTempBlocker(File target) {
        File temp = ShortcutStore.tempFile(target);
        File blocker = new File(temp, "blocker");
        if (blocker.exists()) {
            blocker.delete();
        }
        if (temp.exists()) {
            temp.delete();
        }
    }

    static boolean tempExists(File target) {
        return ShortcutStore.tempFile(target).exists();
    }

    static String overlongEventId() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i <= ShortcutReceipt.MAX_EVENT_ID_LENGTH; i++) {
            builder.append('a');
        }
        return builder.toString();
    }

    static final class Host implements FeatureState.HostFacts {
        String version = "1.4.32";
        boolean permissionsGranted;

        @Override
        public String version() {
            return version;
        }

        @Override
        public boolean hasPermission(String permission) {
            return permissionsGranted;
        }

        @Override
        public boolean supports(String capability) {
            return false;
        }
    }

    // -------------------------------------------------- 1 defaults / restart

    static void defaultsAndRestart() {
        File d = dir("1");
        File lifecycle = lifecycle(d);
        File receipt = receipt(d);
        ShortcutStore store = store(d);

        check("1.default off", !store.state().enabled() && !store.state().installed());
        eq("1.default status", FeatureState.Status.AVAILABLE, store.state().status());
        check("1.default no receipt", !store.hasReceipt());
        check("1.default needs no storage update", !store.needsStorageUpdate());
        check("1.default writes no files", !lifecycle.exists() && !receipt.exists());
        check("1.disable before install refused", !store.disable());
        check("1.tap before enable denied", !store.recordButtonTap("evt-0001", 1L));
        check("1.tap writes no receipt file", !receipt.exists());

        check("1.enable true", store.enable());
        check("1.enabled", store.state().enabled());
        eq("1.enabled status", FeatureState.Status.ENABLED, store.state().status());
        check("1.enabled needs no storage update", !store.needsStorageUpdate());
        check("1.enable records install and consent",
                store.state().installed() && store.state().consent());
        check("1.lifecycle file written", lifecycle.isFile());
        check("1.enable does not create receipt file", !receipt.exists());
        check("1.no temp left", !tempExists(lifecycle));

        ShortcutStore restarted = store(d);
        check("1.restart stays enabled", restarted.state().enabled());
        eq("1.restart status", FeatureState.Status.ENABLED, restarted.state().status());

        check("1.disable true", restarted.disable());
        check("1.disable off", !restarted.state().enabled());
        eq("1.disable status", FeatureState.Status.DISABLED, restarted.state().status());
        check("1.disable retains install and consent",
                restarted.state().installed() && restarted.state().consent());

        ShortcutStore restartedOff = store(d);
        check("1.restart stays disabled", !restartedOff.state().enabled());
        eq("1.restart disabled status", FeatureState.Status.DISABLED,
                restartedOff.state().status());
        check("1.disabled needs no storage update", !restartedOff.needsStorageUpdate());
        check("1.re-enable without reinstall", restartedOff.enable());
        check("1.re-enabled", restartedOff.state().enabled());
    }

    // ------------------------------------- 2 receipt retention / off-only clear

    static void receiptsRetentionAndClear() {
        File d = dir("2");
        File receipt = receipt(d);
        ShortcutStore store = store(d);
        store.enable();

        check("2.first tap recorded", store.recordButtonTap("evt-0001", 1764712800000L));
        check("2.receipt present", store.hasReceipt());
        eq("2.receipt event id", "evt-0001", store.receiptEventId());
        eq("2.receipt at", 1764712800000L, store.receiptAtMs());
        eq("2.receipt count", 1, store.receiptCount());
        check("2.receipt file written", receipt.isFile());
        check("2.no receipt temp left", !tempExists(receipt));

        String expected = "{\"schema\":\"onezion.shortcut.receipt/v1\","
                + "\"event_id\":\"evt-0001\","
                + "\"source\":{\"kind\":\"app_button\"},"
                + "\"action\":\"local.receipt\","
                + "\"status\":\"recorded\","
                + "\"content_included\":false,"
                + "\"at\":1764712800000,"
                + "\"count\":1}";
        eq("2.receipt json uses the existing model", expected,
                ShortcutIngressSource.appButtonReceipt(true, store.receiptEventId(),
                        store.receiptAtMs(), store.receiptCount()));

        check("2.second tap recorded", store.recordButtonTap("evt-0002", 1764712800001L));
        eq("2.count increments", 2, store.receiptCount());
        eq("2.latest id is the newer tap", "evt-0002", store.receiptEventId());

        check("2.clear while enabled denied", !store.clearReceipts());
        check("2.clear denial retains receipt", store.hasReceipt() && store.receiptCount() == 2);

        check("2.disable", store.disable());
        check("2.disabled tap denied", !store.recordButtonTap("evt-0003", 1764712800002L));
        check("2.disabled retains last receipt",
                store.hasReceipt() && store.receiptCount() == 2
                        && "evt-0002".equals(store.receiptEventId()));

        ShortcutStore restarted = store(d);
        check("2.restart disabled retains receipt",
                !restarted.state().enabled() && restarted.hasReceipt()
                        && restarted.receiptCount() == 2);

        check("2.clear when off", restarted.clearReceipts());
        check("2.clear removes receipt", !restarted.hasReceipt());
        String cleared = readText(receipt);
        check("2.clear empties receipt file", cleared == null || cleared.isEmpty());

        ShortcutStore restartedEmpty = store(d);
        check("2.restart after clear has no receipt", !restartedEmpty.hasReceipt());
        check("2.re-enable after clear", restartedEmpty.enable());
        check("2.first tap after clear", restartedEmpty.recordButtonTap("evt-0004", 50L));
        eq("2.count restarts at one", 1, restartedEmpty.receiptCount());
        check("2.clear no-op when already empty",
                restartedEmpty.disable() && restartedEmpty.clearReceipts());
        check("2.clear is idempotent", restartedEmpty.clearReceipts());
    }

    // ------------------------------------------- 3 invalid / future storage

    static void invalidAndFutureStorage() {
        // 3a. Newer lifecycle schema stays off and is never overwritten.
        File d1 = dir("3a");
        File life1 = lifecycle(d1);
        writeText(life1, record(
                ShortcutStore.L_SCHEMA + "=99",
                ShortcutStore.L_ID + "=" + ID,
                ShortcutStore.L_INSTALLED + "=true",
                ShortcutStore.L_ENABLED + "=true",
                ShortcutStore.L_CONSENT + "=true",
                ShortcutStore.L_STATUS + "=ENABLED"));
        String before1 = readText(life1);
        ShortcutStore future = store(d1);
        eq("3.future lifecycle status", FeatureState.Status.UPDATE_REQUIRED,
                future.state().status());
        check("3.future lifecycle off", !future.state().enabled());
        check("3.future lifecycle needs storage update", future.needsStorageUpdate());
        check("3.future lifecycle enable denied", !future.enable());
        check("3.future lifecycle disable denied", !future.disable());
        check("3.future lifecycle tap denied", !future.recordButtonTap("evt-0001", 1L));
        check("3.future lifecycle clear denied", !future.clearReceipts());
        eq("3.future lifecycle storage unchanged", before1, readText(life1));
        eq("3.future lifecycle stays locked after restart",
                FeatureState.Status.UPDATE_REQUIRED, store(d1).state().status());
        check("3.future lifecycle stays flagged after restart",
                store(d1).needsStorageUpdate());

        // 3b. Newer receipt schema is unreadable and is never overwritten.
        File d2 = dir("3b");
        File rec2 = receipt(d2);
        check("3.future receipt setup enable", store(d2).enable());
        writeText(rec2, record(
                ShortcutStore.R_SCHEMA + "=99",
                ShortcutStore.R_EVENT_ID + "=future",
                ShortcutStore.R_AT_MS + "=5",
                ShortcutStore.R_COUNT + "=7"));
        String before2 = readText(rec2);
        ShortcutStore futureReceipt = store(d2);
        check("3.future receipt hidden", !futureReceipt.hasReceipt());
        check("3.future receipt needs storage update",
                futureReceipt.needsStorageUpdate());
        check("3.future receipt tap denied", !futureReceipt.recordButtonTap("evt-0001", 9L));
        check("3.future receipt clear denied", !futureReceipt.clearReceipts());
        eq("3.future receipt storage unchanged", before2, readText(rec2));

        // 3c. Inconsistent current lifecycle record fails closed.
        File d3 = dir("3c");
        writeText(lifecycle(d3), record(
                ShortcutStore.L_SCHEMA + "=1",
                ShortcutStore.L_ID + "=" + ID,
                ShortcutStore.L_INSTALLED + "=true",
                ShortcutStore.L_ENABLED + "=true",
                ShortcutStore.L_CONSENT + "=true",
                ShortcutStore.L_STATUS + "=AVAILABLE"));
        ShortcutStore inconsistent = store(d3);
        check("3.inconsistent record off", !inconsistent.state().enabled());
        eq("3.inconsistent record status", FeatureState.Status.AVAILABLE,
                inconsistent.state().status());
        check("3.inconsistent record needs no storage update",
                !inconsistent.needsStorageUpdate());
        check("3.inconsistent record explicit enable recovers",
                inconsistent.enable() && inconsistent.state().enabled());

        // 3d. Schema 0 must never restore ENABLED, even with all fields valid.
        File d4 = dir("3d");
        File life4 = lifecycle(d4);
        writeText(life4, record(
                ShortcutStore.L_SCHEMA + "=0",
                ShortcutStore.L_ID + "=" + ID,
                ShortcutStore.L_INSTALLED + "=true",
                ShortcutStore.L_ENABLED + "=true",
                ShortcutStore.L_CONSENT + "=true",
                ShortcutStore.L_STATUS + "=ENABLED"));
        ShortcutStore older = store(d4);
        check("3.older schema off", !older.state().enabled());
        eq("3.older schema status", FeatureState.Status.AVAILABLE, older.state().status());
        check("3.older schema needs no storage update", !older.needsStorageUpdate());
        check("3.older schema explicit enable replaces", older.enable());
        check("3.older schema now current",
                readText(life4).contains(ShortcutStore.L_SCHEMA + "=1"));

        // 3e. Wrong-type lifecycle schema is unreadable, not a crash.
        File d5 = dir("3e");
        writeText(lifecycle(d5), "lifecycle_schema=future\n");
        ShortcutStore wrongType = store(d5);
        check("3.wrong-type lifecycle off", !wrongType.state().enabled());
        check("3.wrong-type lifecycle enable recovers", wrongType.enable());

        // 3f. Corrupt receipt fields are treated as no receipt and replaced.
        File d6 = dir("3f");
        File rec6 = receipt(d6);
        check("3.invalid receipt setup enable", store(d6).enable());
        writeText(rec6, record(
                ShortcutStore.R_SCHEMA + "=1",
                ShortcutStore.R_EVENT_ID + "=bad\"id",
                ShortcutStore.R_AT_MS + "=-1",
                ShortcutStore.R_COUNT + "=3"));
        ShortcutStore invalidReceipt = store(d6);
        check("3.invalid receipt hidden", !invalidReceipt.hasReceipt());
        check("3.invalid receipt replaced by tap",
                invalidReceipt.recordButtonTap("evt-0001", 10L));
        eq("3.invalid receipt count resets", 1, invalidReceipt.receiptCount());
        eq("3.invalid receipt id replaced", "evt-0001", invalidReceipt.receiptEventId());

        // 3g. Wrong-type receipt schema is unreadable and replaceable.
        File d7 = dir("3g");
        File rec7 = receipt(d7);
        check("3.wrong-type receipt setup enable", store(d7).enable());
        writeText(rec7, "receipt_schema=x\n");
        ShortcutStore wrongTypeReceipt = store(d7);
        check("3.wrong-type receipt hidden", !wrongTypeReceipt.hasReceipt());
        check("3.wrong-type receipt replaced by tap",
                wrongTypeReceipt.recordButtonTap("evt-0002", 20L));
        eq("3.wrong-type receipt count", 1, wrongTypeReceipt.receiptCount());

        // 3h. Over-max receipt count is invalid and replaceable.
        File d8 = dir("3h");
        File rec8 = receipt(d8);
        check("3.over-max receipt setup enable", store(d8).enable());
        writeText(rec8, record(
                ShortcutStore.R_SCHEMA + "=1",
                ShortcutStore.R_EVENT_ID + "=evt",
                ShortcutStore.R_AT_MS + "=1",
                ShortcutStore.R_COUNT + "=" + (ShortcutStore.MAX_RECEIPT_COUNT + 1)));
        ShortcutStore overMax = store(d8);
        check("3.over-max receipt hidden", !overMax.hasReceipt());
        check("3.over-max receipt replaced by tap",
                overMax.recordButtonTap("evt-0003", 30L));
        eq("3.over-max receipt count resets", 1, overMax.receiptCount());

        // 3i. Oversized lifecycle file is unreadable.
        File d9 = dir("3i");
        StringBuilder big = new StringBuilder();
        for (int i = 0; i <= ShortcutStore.MAX_FILE_BYTES; i++) {
            big.append('x');
        }
        writeText(lifecycle(d9), big.toString());
        check("3.oversized lifecycle off", !store(d9).state().enabled());

        // 3j. Missing or garbage fields read as off.
        File d10 = dir("3j");
        writeText(lifecycle(d10), "lifecycle_schema=1\n");
        check("3.missing lifecycle fields off", !store(d10).state().enabled());
        File d11 = dir("3k");
        writeText(lifecycle(d11), "garbage\n");
        check("3.garbage lifecycle off", !store(d11).state().enabled());
    }

    // ----------------------------------------------------- 4 write failures

    static void writeFailures() {
        // 4a. A failed enable from empty writes neither target nor temp residue.
        File d1 = dir("4a");
        File life1 = lifecycle(d1);
        plantTempBlocker(life1);
        ShortcutStore store1 = store(d1);
        check("4.enable write failure false", !store1.enable());
        check("4.enable write failure stays off", !store1.state().enabled());
        eq("4.enable write failure status", FeatureState.Status.AVAILABLE,
                store1.state().status());
        check("4.enable write failure no target", !life1.exists());
        check("4.enable write failure not published", !store(d1).state().enabled());
        removeTempBlocker(life1);
        check("4.enable retry succeeds", store1.enable() && store1.state().enabled());

        // 4b. A failed disable keeps the last durable enabled state on reopen.
        File d2 = dir("4b");
        File life2 = lifecycle(d2);
        ShortcutStore store2 = store(d2);
        check("4.disable failure setup enable", store2.enable());
        String enabledBefore = readText(life2);
        plantTempBlocker(life2);
        check("4.disable write failure false", !store2.disable());
        check("4.disable write failure stays enabled", store2.state().enabled());
        eq("4.disable write failure storage unchanged", enabledBefore, readText(life2));
        check("4.disable write failure not published", store(d2).state().enabled());
        removeTempBlocker(life2);
        ShortcutStore reopened2 = store(d2);
        check("4.disable retry succeeds",
                reopened2.disable() && !reopened2.state().enabled());

        // 4c. A failed re-enable keeps the durable disabled record.
        File d3 = dir("4c");
        File life3 = lifecycle(d3);
        ShortcutStore store3 = store(d3);
        check("4.re-enable failure setup", store3.enable() && store3.disable());
        String disabledBefore = readText(life3);
        plantTempBlocker(life3);
        check("4.re-enable write failure false", !store3.enable());
        check("4.re-enable write failure stays disabled", !store3.state().enabled());
        eq("4.re-enable write failure storage unchanged", disabledBefore, readText(life3));
        check("4.re-enable write failure not published", !store(d3).state().enabled());
        removeTempBlocker(life3);

        // 4d. A failed receipt write keeps the prior receipt on reopen.
        File d4 = dir("4d");
        File rec4 = receipt(d4);
        ShortcutStore store4 = store(d4);
        check("4.receipt failure setup enable", store4.enable());
        check("4.receipt failure setup tap",
                store4.recordButtonTap("evt-0001", 100L));
        String receiptBefore = readText(rec4);
        plantTempBlocker(rec4);
        check("4.receipt write failure false", !store4.recordButtonTap("evt-0002", 200L));
        check("4.receipt write failure keeps prior",
                store4.hasReceipt() && store4.receiptCount() == 1
                        && "evt-0001".equals(store4.receiptEventId())
                        && store4.receiptAtMs() == 100L);
        eq("4.receipt write failure storage unchanged", receiptBefore, readText(rec4));
        ShortcutStore reopened4 = store(d4);
        check("4.receipt write failure not published",
                reopened4.hasReceipt() && reopened4.receiptCount() == 1
                        && "evt-0001".equals(reopened4.receiptEventId()));
        removeTempBlocker(rec4);
        check("4.receipt retry succeeds",
                reopened4.recordButtonTap("evt-0002", 200L));
        eq("4.receipt retry increments", 2, reopened4.receiptCount());

        // 4e. A failed clear keeps the prior receipt on reopen.
        check("4.clear failure setup disable", reopened4.disable());
        String clearBefore = readText(rec4);
        plantTempBlocker(rec4);
        check("4.clear write failure false", !reopened4.clearReceipts());
        check("4.clear write failure keeps receipt",
                reopened4.hasReceipt() && reopened4.receiptCount() == 2);
        eq("4.clear write failure storage unchanged", clearBefore, readText(rec4));
        check("4.clear write failure not published", store(d4).hasReceipt());
        removeTempBlocker(rec4);
        check("4.clear retry succeeds",
                reopened4.clearReceipts() && !reopened4.hasReceipt());

        // 4f. A failed rename over a directory target preserves the target.
        File d5 = dir("4f");
        File life5 = lifecycle(d5);
        if (!life5.mkdirs()) {
            throw new IllegalStateException("cannot create " + life5);
        }
        ShortcutStore store5 = store(d5);
        check("4.rename failure enable false", !store5.enable());
        check("4.rename failure stays off", !store5.state().enabled());
        check("4.rename failure temp cleaned", !tempExists(life5));
        check("4.rename failure target preserved", life5.isDirectory());
        check("4.rename failure not published", !store(d5).state().enabled());

        // 4g. A stale temp from a previous failed write is ignored and cleaned.
        File d6 = dir("4g");
        File life6 = lifecycle(d6);
        writeText(ShortcutStore.tempFile(life6), record(
                ShortcutStore.L_SCHEMA + "=1",
                ShortcutStore.L_ID + "=" + ID,
                ShortcutStore.L_INSTALLED + "=true",
                ShortcutStore.L_ENABLED + "=true",
                ShortcutStore.L_CONSENT + "=true",
                ShortcutStore.L_STATUS + "=ENABLED"));
        ShortcutStore store6 = store(d6);
        check("4.stale temp is not loaded", !store6.state().enabled());
        check("4.stale temp cleaned on write", store6.enable());
        check("4.stale temp gone after write", !tempExists(life6));
    }

    // ------------------------------------------------ 5 receipt shape / bounds

    static void receiptShapeAndBounds() {
        File d = dir("5");
        ShortcutStore store = store(d);
        store.enable();

        check("5.quote event id rejected", !store.recordButtonTap("evt\"break", 1L));
        check("5.backslash event id rejected", !store.recordButtonTap("evt\\break", 1L));
        check("5.newline event id rejected", !store.recordButtonTap("evt\nbreak", 1L));
        check("5.overlong event id rejected",
                !store.recordButtonTap(overlongEventId(), 1L));
        check("5.negative at rejected", !store.recordButtonTap("evt-0001", -1L));
        check("5.rejected taps write no receipt", !store.hasReceipt() && !receipt(d).exists());
        check("5.zero bounds accepted", store.recordButtonTap("evt-0001", 0L));
        eq("5.zero at persisted", 0L, store.receiptAtMs());
        eq("5.zero at count", 1, store.receiptCount());

        File capDir = dir("5cap");
        File capReceipt = receipt(capDir);
        check("5.cap setup enable", store(capDir).enable());
        writeText(capReceipt, record(
                ShortcutStore.R_SCHEMA + "=1",
                ShortcutStore.R_EVENT_ID + "=evt-last",
                ShortcutStore.R_AT_MS + "=1",
                ShortcutStore.R_COUNT + "=" + ShortcutStore.MAX_RECEIPT_COUNT));
        ShortcutStore atCap = store(capDir);
        check("5.cap receipt readable", atCap.hasReceipt());
        eq("5.cap receipt count", ShortcutStore.MAX_RECEIPT_COUNT, atCap.receiptCount());
        check("5.count cap denies another tap", !atCap.recordButtonTap("evt-next", 2L));
        eq("5.count cap retains count", ShortcutStore.MAX_RECEIPT_COUNT,
                atCap.receiptCount());
        eq("5.count cap retains event", "evt-last", atCap.receiptEventId());
    }

    // ------------------------------------------------- 6 namespace separation

    static void namespaceSeparation() {
        File d = dir("6");
        ShortcutStore store = store(d);
        store.enable();
        store.recordButtonTap("evt-0001", 1L);
        store.disable();

        String lifeText = readText(lifecycle(d));
        String recText = readText(receipt(d));
        check("6.lifecycle and receipt files differ",
                !lifecycle(d).getPath().equals(receipt(d).getPath()));
        check("6.lifecycle file exists", lifeText != null);
        check("6.receipt file exists", recText != null);
        check("6.lifecycle file namespaced",
                lifeText != null && lifeText.contains("lifecycle_"));
        check("6.receipt file namespaced",
                recText != null && recText.contains("receipt_"));
        check("6.lifecycle file has no receipt keys",
                lifeText != null && !lifeText.contains("receipt_"));
        check("6.receipt file has no lifecycle keys",
                recText != null && !recText.contains("lifecycle_"));

        File otherReceipt = new File(d, "other-receipts");
        ShortcutStore swapped =
                new ShortcutStore(DESCRIPTOR, new Host(), lifecycle(d), otherReceipt);
        check("6.replacing the receipt file loses only the receipt",
                !swapped.hasReceipt() && !swapped.state().enabled()
                        && swapped.state().status() == FeatureState.Status.DISABLED);
    }

    // --------------------------------------------------- 7 host-facts scope

    static void hostFactsScope() {
        File d = dir("7");
        Host host = new Host();
        ShortcutStore permissioned =
                new ShortcutStore(PERMISSIONED, host, lifecycle(d), receipt(d));
        check("7.permissioned enable denied", !permissioned.enable());
        check("7.permissioned off", !permissioned.state().enabled());
        check("7.permissioned writes nothing", !lifecycle(d).exists());
        host.permissionsGranted = true;
        check("7.permissioned grant enables",
                permissioned.enable() && permissioned.state().enabled());
    }
}
JAVA

cat > "$T/ShortcutPluginApiCheck.java" <<'JAVA'
package ai.onezion.phoneclip;

import android.content.Context;

/**
 * Compile-only mirror of the calls the landed FeatureCenter UI makes. Never
 * run: it proves the package-private facade signature matches.
 */
final class ShortcutPluginApiCheck {
    private ShortcutPluginApiCheck() {
    }

    static void use(Context context) {
        ShortcutPlugin plugin = new ShortcutPlugin(context);
        FeatureState state = plugin.state();
        boolean enabled = state.enabled();
        boolean installed = state.installed();
        FeatureState.Status status = state.status();
        boolean enable = plugin.enable();
        boolean disable = plugin.disable();
        boolean recorded = plugin.recordButtonTap();
        ShortcutPlugin.Receipt receipt = plugin.latestReceipt();
        if (receipt != null) {
            long at = receipt.atMs();
            int count = receipt.count();
        }
        boolean cleared = plugin.clearReceipts();
        boolean needsUpdate = plugin.needsStorageUpdate();
    }
}
JAVA

cat > "$T/ShortcutPluginFactsTest.java" <<'JAVA'
package ai.onezion.phoneclip;

/** Runtime check of the pure host facts; android.jar is on the classpath. */
public final class ShortcutPluginFactsTest {
    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        FeatureState.HostFacts facts = ShortcutPlugin.hostFacts("1.4.32");
        check("8.facts version", "1.4.32".equals(facts.version()));
        check("8.facts denies a declared permission",
                !facts.hasPermission("android.permission.POST_NOTIFICATIONS"));
        check("8.facts denies another permission",
                !facts.hasPermission("android.permission.RECORD_AUDIO"));
        check("8.facts supports no capability", !facts.supports("inference"));
        check("8.facts fallback version for invalid input",
                "0.0.0".equals(ShortcutPlugin.hostFacts("not-a-version").version()));
        check("8.facts fallback version for null",
                "0.0.0".equals(ShortcutPlugin.hostFacts(null).version()));

        System.out.println("RESULT: " + pass + " passed, " + fail + " failed");
        if (fail > 0) {
            System.exit(1);
        }
    }

    private static void check(String name, boolean ok) {
        (ok ? System.out : System.err).println((ok ? "PASS  " : "FAIL  ") + name);
        if (ok) {
            pass++;
        } else {
            fail++;
        }
    }
}
JAVA

PURE_SOURCES=(
    "$SRC/FeatureCatalog.java"
    "$SRC/FeatureState.java"
    "$SRC/FeatureStore.java"
    "$SRC/ShortcutReceipt.java"
    "$SRC/ShortcutIngressSource.java"
    "$SRC/ShortcutStore.java"
)

# 7. Pure host compile and run. Missing production sources are a red run.
# set -e makes a javac failure abort the whole shell instead of letting later
# checks continue and mask it.
"$JAVAC" --release 17 -Xlint:all -Werror -d "$T/classes" \
    "${PURE_SOURCES[@]}" "$T/ShortcutPluginStoreTest.java"
check "7.pure compile succeeded" 1

set +e
"$JAVA" -cp "$T/classes" ai.onezion.phoneclip.ShortcutPluginStoreTest "$T/data" \
    > "$T/harness.out" 2>&1
java_rc=$?
set -e
cat "$T/harness.out"

h_pass=$(grep -c '^PASS  ' "$T/harness.out" 2>/dev/null || true)
h_fail=$(grep -c '^FAIL  ' "$T/harness.out" 2>/dev/null || true)
pass=$((pass + h_pass))
fail=$((fail + h_fail))
if [ "$java_rc" -eq 0 ]; then
    check "7.harness exit status is zero" 1
else
    check "7.harness exit status is zero" 0 "exit $java_rc"
fi

# 8. Compile-only Android pass plus a pure host-facts run against android.jar.
"$JAVAC" --release 17 -Xlint:all -Werror -cp "$JAR" -d "$T/plugin-classes" \
    "${PURE_SOURCES[@]}" \
    "$SRC/ShortcutPlugin.java" \
    "$T/ShortcutPluginApiCheck.java" \
    "$T/ShortcutPluginFactsTest.java"
check "8.ShortcutPlugin compiles against android.jar and the landed UI calls" 1

set +e
"$JAVA" -cp "$T/plugin-classes:$JAR" \
    ai.onezion.phoneclip.ShortcutPluginFactsTest > "$T/facts.out" 2>&1
facts_rc=$?
set -e
cat "$T/facts.out"

f_pass=$(grep -c '^PASS  ' "$T/facts.out" 2>/dev/null || true)
f_fail=$(grep -c '^FAIL  ' "$T/facts.out" 2>/dev/null || true)
pass=$((pass + f_pass))
fail=$((fail + f_fail))
if [ "$facts_rc" -eq 0 ]; then
    check "8.host facts exit status is zero" 1
else
    check "8.host facts exit status is zero" 0 "exit $facts_rc"
fi

# 9. Source scans: no payload, delivery, or stale platform surface.
PLUGIN_SCAN=(
    'ClipboardManager'
    'getPrimaryClip'
    'java\.net'
    'HttpURLConnection'
    'Tasker'
    'Accessibility'
    'KeyEvent'
    'InputManager'
    'sendBroadcast'
    'requestPermissions'
    'checkSelfPermission'
    'android\.permission'
    'token'
    'clipboard'
    'SharedPreferences'
)
STORE_SCAN=("${PLUGIN_SCAN[@]}" 'import[[:space:]]+android')

for p in "${PLUGIN_SCAN[@]}"; do
    if grep -E -i -n "$p" "$SRC/ShortcutPlugin.java" >/dev/null 2>&1; then
        check "9.ShortcutPlugin.java free of /$p/" 0
    else
        check "9.ShortcutPlugin.java free of /$p/" 1
    fi
done
for p in "${STORE_SCAN[@]}"; do
    if grep -E -i -n "$p" "$SRC/ShortcutStore.java" >/dev/null 2>&1; then
        check "9.ShortcutStore.java free of /$p/" 0
    else
        check "9.ShortcutStore.java free of /$p/" 1
    fi
done

# 10. Minimum-SDK and durability-shape checks on the new production files.
for f in "$SRC/ShortcutPlugin.java" "$SRC/ShortcutStore.java"; do
    if grep -E -n 'List\.of|List\.copyOf|Set\.of|Map\.of|Files\.readString|Files\.writeString|java\.nio\.file' \
            "$f" >/dev/null 2>&1; then
        check "10.$(basename "$f") avoids newer collection/file APIs" 0
    else
        check "10.$(basename "$f") avoids newer collection/file APIs" 1
    fi
done

if grep -q 'Collections.emptyList()' "$SRC/ShortcutPlugin.java"; then
    check "10.empty descriptor uses Collections.emptyList" 1
else
    check "10.empty descriptor uses Collections.emptyList" 0
fi

if grep -q 'getFD().sync()' "$SRC/ShortcutStore.java" \
        && grep -q 'renameTo' "$SRC/ShortcutStore.java"; then
    check "10.store syncs a temp then renames atomically" 1
else
    check "10.store syncs a temp then renames atomically" 0
fi

if grep -q 'ShortcutIngressSource.appButtonReceipt' "$SRC/ShortcutStore.java"; then
    check "10.record path goes through the existing app_button ingress" 1
else
    check "10.record path goes through the existing app_button ingress" 0
fi

# 11. The whole run stays within the 10 MiB host budget.
kb=$(du -sk "$T" | awk '{print $1}')
if [ "$kb" -le 10240 ]; then
    check "11.temp dir under 10 MiB" 1
else
    check "11.temp dir under 10 MiB" 0 "${kb} KiB"
fi

echo "RESULT: $pass passed, $fail failed"
if [ "$fail" -ne 0 ]; then
    exit 1
fi
