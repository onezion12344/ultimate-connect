package ai.onezion.trackpad;

/**
 * Pure gesture-to-HID-report translation, kept free of Android imports so the
 * host JVM test can drive it deterministically.
 *
 * Reports are 4 bytes, no report ID: buttons, dx, dy, wheel.
 * dx/dy are relative signed 8-bit counts; wheel is a signed notch count.
 */
final class MouseEngine {

    interface Sink {
        void report(int buttons, int dx, int dy, int wheel);
    }

    static final int LEFT = 0x01;
    static final int RIGHT = 0x02;

    /** Touch pixels to HID counts. */
    static final float SENSITIVITY = 1.35f;
    /** Never move more than this in one report; the remainder carries over. */
    static final int MAX_STEP = 24;
    /** Bound the carry so a wild fling cannot queue seconds of motion. */
    static final float MAX_ACCUM = 200f;
    /** Touch pixels per wheel notch. */
    static final float SCROLL_STEP = 18f;
    /** Finger travel below this still counts as a tap. */
    static final float TAP_SLOP = 10f;
    static final long TAP_MS = 350L;
    static final int MAX_WHEEL_PER_EVENT = 3;

    private final Sink sink;

    private boolean down;
    private boolean two;
    private boolean moved;
    private boolean scrolled;
    private long downTime;
    private long twoTime;
    private float lastX;
    private float lastY;
    private float lastY2;
    private float travel;
    private float accX;
    private float accY;
    private float scrollAcc;

    MouseEngine(Sink sink) {
        if (sink == null) throw new IllegalArgumentException("sink");
        this.sink = sink;
    }

    boolean isDown() {
        return down;
    }

    boolean isTwoFinger() {
        return two;
    }

    /** First finger down. Always starts a fresh gesture. */
    void down(float x, float y, long t) {
        down = true;
        two = false;
        moved = false;
        scrolled = false;
        downTime = t;
        travel = 0f;
        lastX = x;
        lastY = y;
        accX = 0f;
        accY = 0f;
        scrollAcc = 0f;
    }

    /** A second finger joined the gesture. */
    void secondDown(float x, float y, long t) {
        if (!down || two) return;
        two = true;
        twoTime = t;
        lastY2 = y;
        scrollAcc = 0f;
        travel = 0f;
        scrolled = false;
        accX = 0f;
        accY = 0f;
    }

    /** Single-pointer move. */
    void move(float x, float y, long t) {
        move(x, y, Float.NaN, Float.NaN, t);
    }

    /** Move with one or two active pointers; x2/y2 are ignored unless two. */
    void move(float x, float y, float x2, float y2, long t) {
        if (!down) return;
        if (!two) {
            float dx = x - lastX;
            float dy = y - lastY;
            lastX = x;
            lastY = y;
            travel += Math.abs(dx) + Math.abs(dy);
            if (travel > TAP_SLOP) moved = true;
            postMotion(dx, dy);
        } else {
            float dy1 = y - lastY;
            float dy2 = y2 - lastY2;
            lastX = x;
            lastY = y;
            lastY2 = y2;
            float dy = (dy1 + dy2) / 2f;
            travel += Math.abs(dy);
            if (travel > TAP_SLOP) moved = true;
            scrollAcc += dy;
            emitWheel();
        }
    }

    /** The second finger lifted; the first may still be down. */
    void secondUp(long t) {
        if (!down || !two) return;
        boolean tap = !moved && !scrolled && travel <= TAP_SLOP
                && (t - twoTime) <= TAP_MS;
        two = false;
        // Whatever the remaining finger does, it must not turn into a click.
        moved = true;
        scrolled = true;
        scrollAcc = 0f;
        accX = 0f;
        accY = 0f;
        if (tap) click(RIGHT);
    }

    /** Last finger up. */
    void up(float x, float y, long t) {
        if (!down) return;
        if (!two) {
            float dx = x - lastX;
            float dy = y - lastY;
            travel += Math.abs(dx) + Math.abs(dy);
            if (travel > TAP_SLOP) moved = true;
            if (!moved && (t - downTime) <= TAP_MS) {
                click(LEFT);
            } else {
                postMotion(dx, dy);
            }
        } else {
            boolean tap = !moved && !scrolled && travel <= TAP_SLOP
                    && (t - twoTime) <= TAP_MS;
            if (tap) click(RIGHT);
        }
        reset();
    }

    /** Cancel: forget the gesture without emitting a click or a held button. */
    void cancel() {
        reset();
    }

    private void reset() {
        down = false;
        two = false;
        moved = false;
        scrolled = false;
        travel = 0f;
        accX = 0f;
        accY = 0f;
        scrollAcc = 0f;
    }

    private void click(int button) {
        sink.report(button, 0, 0, 0);
        sink.report(0, 0, 0, 0);
    }

    private void postMotion(float dx, float dy) {
        accX = clampAccum(accX + dx * SENSITIVITY);
        accY = clampAccum(accY + dy * SENSITIVITY);
        int ix = (int) accX;
        int iy = (int) accY;
        if (ix == 0 && iy == 0) return;
        ix = clampStep(ix);
        iy = clampStep(iy);
        accX -= ix;
        accY -= iy;
        sink.report(0, ix, iy, 0);
    }

    /** Positive wheel = scroll up (fingers move up). */
    private void emitWheel() {
        int sent = 0;
        while (sent < MAX_WHEEL_PER_EVENT && scrollAcc >= SCROLL_STEP) {
            scrollAcc -= SCROLL_STEP;
            scrolled = true;
            sent++;
            sink.report(0, 0, 0, -1);
        }
        while (sent < MAX_WHEEL_PER_EVENT && scrollAcc <= -SCROLL_STEP) {
            scrollAcc += SCROLL_STEP;
            scrolled = true;
            sent++;
            sink.report(0, 0, 0, 1);
        }
        if (sent == MAX_WHEEL_PER_EVENT) scrollAcc = 0f;
    }

    private static int clampStep(int v) {
        if (v > MAX_STEP) return MAX_STEP;
        if (v < -MAX_STEP) return -MAX_STEP;
        return v;
    }

    private static float clampAccum(float v) {
        if (v > MAX_ACCUM) return MAX_ACCUM;
        if (v < -MAX_ACCUM) return -MAX_ACCUM;
        return v;
    }
}
