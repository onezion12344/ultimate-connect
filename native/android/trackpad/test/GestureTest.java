package ai.onezion.trackpad;

import java.util.ArrayList;
import java.util.List;

/** Host-only deterministic checks for gesture -> HID report translation. */
public final class GestureTest {

    private static int pass;
    private static int fail;
    private static final List<int[]> reports = new ArrayList<>();
    private static MouseEngine engine;

    private static void check(String name, boolean ok) {
        (ok ? System.out : System.err).println((ok ? "PASS  " : "FAIL  ") + name);
        if (ok) pass++; else fail++;
    }

    private static void start() {
        reports.clear();
        engine = new MouseEngine((b, x, y, w) -> reports.add(new int[]{b, x, y, w}));
    }

    private static boolean onlyClicks(int first) {
        return reports.size() == 2
                && reports.get(0)[0] == first
                && reports.get(1)[0] == 0
                && reports.get(0)[1] == 0 && reports.get(0)[2] == 0
                && reports.get(1)[1] == 0 && reports.get(1)[2] == 0;
    }

    /** A tap may carry a little cursor motion before the click. */
    private static boolean endsWithClick(int button) {
        int n = reports.size();
        return n >= 2
                && reports.get(n - 2)[0] == button
                && reports.get(n - 1)[0] == 0;
    }

    private static int sumDx() {
        int s = 0;
        for (int[] r : reports) s += r[1];
        return s;
    }

    private static int sumWheel() {
        int s = 0;
        for (int[] r : reports) s += r[3];
        return s;
    }

    private static boolean anyButton() {
        for (int[] r : reports) if (r[0] != 0) return true;
        return false;
    }

    public static void main(String[] args) {
        // --- relative motion -------------------------------------------------
        start();
        engine.down(100, 100, 0);
        engine.move(100.4f, 100, 10);
        check("sub-count motion emits nothing", reports.isEmpty());
        engine.move(100.8f, 100, 20);
        check("fractional motion accumulates to one count", sumDx() == 1);
        engine.cancel();

        start();
        engine.down(0, 0, 0);
        engine.move(1000, 0, 10);
        check("one report is capped", reports.size() == 1 && reports.get(0)[1] <= MouseEngine.MAX_STEP);
        engine.move(1001, 0, 20);
        check("capped carry continues on the next event", reports.size() == 2 && reports.get(1)[1] > 0);
        engine.cancel();

        start();
        engine.down(0, 0, 0);
        engine.move(10, 10, 10);
        int[] diag = reports.get(0);
        check("diagonal axes are both bounded",
                Math.abs(diag[1]) <= MouseEngine.MAX_STEP && Math.abs(diag[2]) <= MouseEngine.MAX_STEP);
        check("motion never presses a button", !anyButton());
        engine.cancel();

        start();
        engine.down(0, 0, 0);
        engine.move(-1000, -1000, 10);
        check("negative motion is bounded and signed",
                reports.get(0)[1] < 0 && reports.get(0)[2] < 0
                        && reports.get(0)[1] >= -MouseEngine.MAX_STEP
                        && reports.get(0)[2] >= -MouseEngine.MAX_STEP);

        // --- taps ------------------------------------------------------------
        start();
        engine.down(50, 50, 0);
        engine.up(50, 50, 100);
        check("quick still tap = left press + release", onlyClicks(MouseEngine.LEFT));

        start();
        engine.down(50, 50, 0);
        engine.up(50, 50, 600);
        check("held then released does not click", reports.isEmpty());

        start();
        engine.down(50, 50, 0);
        engine.move(90, 50, 30);
        engine.up(90, 50, 100);
        check("drag does not click", !anyButton());

        start();
        engine.down(50, 50, 0);
        engine.move(54, 50, 20);
        engine.up(54, 50, 100);
        check("jittered tap still clicks", endsWithClick(MouseEngine.LEFT));

        // --- two fingers -----------------------------------------------------
        start();
        engine.down(50, 50, 0);
        engine.secondDown(150, 50, 20);
        engine.secondUp(80);
        engine.up(50, 50, 100);
        check("two-finger tap = right press + release only", onlyClicks(MouseEngine.RIGHT));

        start();
        engine.down(50, 50, 0);
        engine.secondDown(150, 50, 20);
        engine.move(50, 70, 150, 70, 30);
        engine.secondUp(60);
        engine.up(50, 70, 100);
        check("two fingers down scroll down", sumWheel() == -1);
        check("scrolling never clicks", !anyButton());

        start();
        engine.down(50, 100, 0);
        engine.secondDown(150, 100, 20);
        engine.move(50, 80, 150, 80, 30);
        engine.secondUp(60);
        engine.up(50, 80, 100);
        check("two fingers up scroll up", sumWheel() == 1);

        start();
        engine.down(50, 100, 0);
        engine.secondDown(150, 100, 20);
        engine.move(50, 102, 150, 103, 30);
        engine.secondUp(60);
        check("small two-finger jitter still right-clicks", onlyClicks(MouseEngine.RIGHT));

        start();
        engine.down(50, 50, 0);
        engine.secondDown(150, 50, 20);
        engine.move(50, 50, 150, 90, 30);
        engine.secondUp(40);
        engine.up(50, 50, 100);
        check("asymmetric two-finger drag does not click", !anyButton());

        // --- cancel / state --------------------------------------------------
        start();
        engine.down(50, 50, 0);
        engine.cancel();
        engine.up(50, 50, 100);
        check("cancel suppresses the click", reports.isEmpty());
        check("cancel clears down state", !engine.isDown());

        start();
        engine.down(50, 50, 0);
        engine.secondDown(150, 50, 10);
        engine.cancel();
        check("cancel also clears two-finger state", !engine.isDown() && !engine.isTwoFinger());

        start();
        engine.secondDown(1, 1, 0);
        engine.move(10, 10, 10);
        engine.secondUp(20);
        engine.up(1, 1, 30);
        check("events without a down are ignored", reports.isEmpty());

        System.out.println(pass + " passed, " + fail + " failed");
        if (fail != 0) System.exit(1);
    }
}
