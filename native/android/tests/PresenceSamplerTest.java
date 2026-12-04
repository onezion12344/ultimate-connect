package ai.onezion.phoneclip;

/**
 * Host regression for the pure presence state machine.
 *
 * The Ace 3 Pro ANR (29 events, every one a SCREEN_ON/OFF broadcast, every
 * thread frozen in get_signal by the ColorOS Hans freezer) ended the
 * receiver-driven design. Presence is now sampled: when a heartbeat payload is
 * built and on the 60 s watchdog tick. This test pins the two rules the wire
 * format depends on:
 *
 *   * busy = interactive AND keyguard not locked; everything else is idle;
 *   * since = first observation of the CURRENT state, not the latest sample;
 *   * a sample only needs an immediate heartbeat when the state has not
 *     already been carried by one.
 */
public class PresenceSamplerTest {
    static int pass, fail;

    static void check(String name, boolean ok) {
        (ok ? System.out : System.err).println((ok ? "PASS  " : "FAIL  ") + name);
        if (ok) pass++; else fail++;
    }

    static void eq(String name, Object got, Object want) {
        check(name + " (got " + got + ", want " + want + ")",
                got == null ? want == null : got.equals(want));
    }

    public static void main(String[] args) {
        // --- pure state rule -------------------------------------------------
        eq("screen off is idle", Presence.stateOf(false, false), Presence.IDLE);
        eq("screen off while locked is idle", Presence.stateOf(false, true), Presence.IDLE);
        eq("interactive + locked is idle", Presence.stateOf(true, true), Presence.IDLE);
        eq("interactive + unlocked is busy", Presence.stateOf(true, false), Presence.BUSY);

        // --- since = first observation of the current state ------------------
        Presence p = new Presence();
        String[] a = p.sample(false, false, 1000);
        eq("first sample is idle", a[0], Presence.IDLE);
        eq("first sample stamps since", a[1], "1000");

        String[] b = p.sample(false, true, 1060);
        eq("repeated idle keeps its since", b[1], "1000");

        String[] c = p.sample(true, false, 1120);
        eq("idle -> busy changes state", c[0], Presence.BUSY);
        eq("idle -> busy restamps since", c[1], "1120");

        String[] d = p.sample(true, false, 1180);
        eq("repeated busy keeps its since", d[1], "1120");

        String[] e = p.sample(true, true, 1240);
        eq("interactive but locked is idle", e[0], Presence.IDLE);
        eq("busy -> locked restamps since", e[1], "1240");

        String[] f = p.sample(false, false, 1300);
        eq("screen off is still idle", f[0], Presence.IDLE);
        eq("idle reached another way keeps its since", f[1], "1240");

        String[] g = p.sample(true, false, 1360);
        eq("second busy entry restamps since", g[1], "1360");

        // --- last-sent bookkeeping -------------------------------------------
        Presence q = new Presence();
        String[] s1 = q.sample(true, false, 500);
        check("a never-sent sample is unsent", q.unsent(s1));
        q.markSent(s1);
        check("the pair carried by a heartbeat is no longer unsent", !q.unsent(s1));

        String[] s2 = q.sample(true, false, 560);
        check("an unchanged sample stays sent", !q.unsent(s2));

        String[] s3 = q.sample(false, false, 620);
        check("a state change after a heartbeat is unsent", q.unsent(s3));
        q.markSent(s3);
        check("the changed pair is sent once its heartbeat carries it", !q.unsent(s3));

        String[] s4 = q.sample(true, false, 680);
        check("flipping back is unsent again", q.unsent(s4));

        System.out.println();
        System.out.println("RESULT: " + (pass + fail) + " checks, "
                + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
