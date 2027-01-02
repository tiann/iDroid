// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * A touchpad's fingers as a Mac's pointer, clicks, scrolling and swipes. With the pointer
 * captured Android recognizes no gesture of its own on the touchpad and the panel gets where
 * each finger is, so a swipe of three or four fingers is macOS's and not Android's Home.
 *
 * <p>Positions are millimetres on the touchpad. Nothing of Android here, so that a test on a
 * host plays whole gestures. Used from the main thread.
 */
final class MacTouchpad {
    static final int LEFT = 1, RIGHT = 2;
    static final int SWIPE_LEFT = 0, SWIPE_RIGHT = 1, SWIPE_UP = 2, SWIPE_DOWN = 3;

    interface Output {
        /** The buttons held, and a move in the Mac's pixels. */
        void pointer(long nanos, int buttons, float dx, float dy);
        /** A scroll in wheel units (TouchpadScroll), positive advancing the document down and right. */
        void wheel(float dy, float dx);
        /** Three or more fingers swiped the way they moved, once a gesture. */
        void swipe(int direction);
    }

    private static final long MS = 1_000_000L;
    private static final long TAP = 250 * MS, TAP_DRAG = 300 * MS;
    /** A finger left from a scroll moves the pointer only after this: the two never lift at once. */
    private static final long SETTLE = 120 * MS;
    private static final long FLING_WAIT = 60 * MS;
    private static final float STILL = 0.4f, TAP_SLOP = 1.5f, SCROLL_SLOP = 1f, SWIPE = 12f;
    /** Pixels scrolled for a millimetre. */
    private static final float SCROLL = 12f;
    private static final float FLING_FROM = 40f, FLING_TO = 6f, FLING_TIME = 0.325f;
    private static final int FINGERS = 10;

    private final Output out;
    private final int[] ids = new int[FINGERS];
    private final float[] x = new float[FINGERS], y = new float[FINGERS];
    private final float[] startX = new float[FINGERS], startY = new float[FINGERS];
    private int count, most;
    private long began, last, changed, lastTap, lastScroll;
    private boolean tapDrag, tapped, moved, scrolling, swiped, dragging, pressedOnce;
    private int held;
    private float panX, panY, speedX, speedY;  // millimetres, millimetres a second
    private long flingAt;
    private boolean flinging, dropped;

    MacTouchpad(Output out) {
        this.out = out;
    }

    /**
     * The fingers on the touchpad at `nanos`, none as the last lifts, and its buttons.
     * `width`: the Mac's screen in pixels, which the pointer's speed goes by.
     */
    void frame(long nanos, int n, int[] id, float[] px, float[] py, int buttons, float width) {
        n = Math.min(n, FINGERS);
        for (int i = 0; i < n; i++) if (!finite(px[i]) || !finite(py[i])) return;
        if (dropped) {
            dropped = n > 0;
            return;
        }
        boolean touched = count > 0;
        if (!touched && n > 0) begin(nanos, n);
        float seconds = Math.max(0.001f, (nanos - last) / 1e9f);
        last = nanos;

        // What each finger that stayed did: the mean for two and more, the largest for a drag,
        // where the thumb on the button rests.
        float sumX = 0, sumY = 0, bigX = 0, bigY = 0, reach = 0;
        int stayed = 0;
        float[] fromX = new float[FINGERS], fromY = new float[FINGERS];
        for (int i = 0; i < n; i++) {
            int old = find(id[i]);
            fromX[i] = old < 0 ? px[i] : startX[old];
            fromY[i] = old < 0 ? py[i] : startY[old];
            if (old < 0) continue;
            float dx = px[i] - x[old], dy = py[i] - y[old];
            sumX += dx;
            sumY += dy;
            if (dx * dx + dy * dy > bigX * bigX + bigY * bigY) {
                bigX = dx;
                bigY = dy;
            }
            reach = Math.max(reach, (float) Math.hypot(px[i] - fromX[i], py[i] - fromY[i]));
            stayed++;
        }
        boolean same = n == count && stayed == n;
        if (!same) {
            changed = nanos;
            panX = panY = 0;
        }
        count = n;
        for (int i = 0; i < n; i++) {
            ids[i] = id[i];
            x[i] = px[i];
            y[i] = py[i];
            startX[i] = fromX[i];
            startY[i] = fromY[i];
        }
        most = Math.max(most, n);
        if (reach > TAP_SLOP) moved = true;

        press(nanos, n, buttons);
        if (n == 0) {
            if (touched) end(nanos);
            return;
        }
        if (stayed == 0) return;
        if (held != 0) {
            move(nanos, held, bigX, bigY, seconds, width);
        } else if (n == 1) {
            one(nanos, bigX, bigY, reach, seconds, width);
        } else if (same && n == 2 && most == 2) {
            two(nanos, sumX / 2, sumY / 2, seconds);
        } else if (same && n >= 3) {
            many(sumX / n, sumY / n);
        }
    }

    /**
     * Where the fingers were as one lifts, which may be further than the last frame had them: a
     * frame of its own, before the one without that finger. Nothing if none moved.
     */
    void lifting(long nanos, int n, int[] id, float[] px, float[] py, int buttons, float width) {
        if (count == 0) return;  // of a gesture already over
        for (int i = 0; i < Math.min(n, FINGERS); i++) {
            int old = find(id[i]);
            if (old < 0 || px[i] != x[old] || py[i] != y[old]) {
                frame(nanos, n, id, px, py, buttons, width);
                return;
            }
        }
    }

    /** Android takes back a finger that lifts (a palm): what is left is no tap and no fling. */
    void canceledLift() {
        moved = true;
        scrolling = tapped = false;
        speedX = speedY = 0;
    }

    /** Lets go of all: the capture ended, or Android took the gesture. */
    void cancel(long nanos) {
        if (held != 0) out.pointer(nanos, 0, 0, 0);
        held = count = 0;
        dragging = flinging = tapped = false;
    }

    /** As cancel, with fingers still down: what they do until the last lifts is nothing. */
    void drop(long nanos) {
        boolean down = count > 0;
        cancel(nanos);
        dropped |= down;
    }

    /** As drop, telling nobody: the connection the gesture was for is gone. */
    void forget() {
        held = 0;
        drop(0);
    }

    /** A first finger comes down: whatever was dropped has ended, told or not. */
    void down() {
        dropped = false;
    }

    /** Goes on with a scroll after the fingers lifted; false once it has run out. */
    boolean fling(long nanos) {
        if (!flinging) return false;
        float seconds = Math.min(0.1f, (nanos - flingAt) / 1e9f);
        if (seconds <= 0) return true;
        flingAt = nanos;
        scroll(speedX * seconds, speedY * seconds);
        float left = (float) Math.exp(-seconds / FLING_TIME);
        speedX *= left;
        speedY *= left;
        if (Math.hypot(speedX, speedY) < FLING_TO) flinging = false;
        return flinging;
    }

    private void begin(long nanos, int n) {
        began = changed = last = nanos;
        most = n;
        // Resting a finger stops a scroll that still runs, and that is no click.
        pressedOnce = flinging;
        flinging = moved = scrolling = swiped = false;
        tapDrag = tapped && nanos - lastTap < TAP_DRAG && n == 1;
        tapped = false;
        panX = panY = speedX = speedY = 0;
    }

    private void press(long nanos, int n, int buttons) {
        if (dragging) return;  // a tap's drag ends with its finger
        int now = buttons == 0 ? 0 : held != 0 ? held : (buttons & RIGHT) != 0 || n == 2 ? RIGHT : LEFT;
        if (now == held) return;
        held = now;
        pressedOnce = true;
        out.pointer(nanos, held, 0, 0);
    }

    private void one(long nanos, float dx, float dy, float reach, float seconds, float width) {
        if (most >= 3 || most == 2 && nanos - changed < SETTLE) return;
        if (tapDrag && !dragging) {
            if (reach <= TAP_SLOP) return;
            held = LEFT;
            dragging = true;
            out.pointer(nanos, held, 0, 0);
        } else if (reach <= STILL && !moved) {
            return;  // a finger that only taps leaves the pointer where it is
        }
        move(nanos, held, dx, dy, seconds, width);
    }

    private void two(long nanos, float dx, float dy, float seconds) {
        panX += dx;
        panY += dy;
        if (!scrolling) {
            if (Math.hypot(panX, panY) <= SCROLL_SLOP) return;
            scrolling = moved = true;
        }
        float k = Math.min(1f, seconds / 0.03f);  // over some samples: one alone is rough
        speedX += (dx / seconds - speedX) * k;
        speedY += (dy / seconds - speedY) * k;
        lastScroll = nanos;
        scroll(dx, dy);
    }

    private void many(float dx, float dy) {
        panX += dx;
        panY += dy;
        float ax = Math.abs(panX), ay = Math.abs(panY);
        if (swiped || Math.max(ax, ay) < SWIPE || Math.max(ax, ay) < 1.5f * Math.min(ax, ay)) return;
        swiped = moved = true;
        out.swipe(ax > ay ? panX < 0 ? SWIPE_LEFT : SWIPE_RIGHT : panY < 0 ? SWIPE_UP : SWIPE_DOWN);
    }

    private void end(long nanos) {
        if (dragging) {
            dragging = false;
            held = 0;
            out.pointer(nanos, 0, 0, 0);
        } else if (!moved && !pressedOnce && most <= 2 && nanos - began < TAP) {
            out.pointer(nanos, most == 2 ? RIGHT : LEFT, 0, 0);
            out.pointer(nanos, 0, 0, 0);
            tapped = most == 1;
            lastTap = nanos;
        } else if (scrolling && most == 2 && nanos - lastScroll < FLING_WAIT
                && Math.hypot(speedX, speedY) > FLING_FROM) {
            flinging = true;
            flingAt = nanos;
        }
    }

    /** The document follows the fingers, as a Mac's does. */
    private void scroll(float dx, float dy) {
        if (dx != 0 || dy != 0) out.wheel(TouchpadScroll.wheel(-dy * SCROLL), TouchpadScroll.wheel(-dx * SCROLL));
    }

    private void move(long nanos, int buttons, float dx, float dy, float seconds, float width) {
        if (dx == 0 && dy == 0) return;
        float k = gain((float) Math.hypot(dx, dy) / seconds) * width;
        out.pointer(nanos, buttons, dx * k, dy * k);
    }

    /** Parts of the screen's width for a millimetre: fine where the finger is slow, far where it is fast. */
    static float gain(float speed) {
        float t = Math.max(0f, Math.min(1f, (speed - 15f) / 235f));
        return 1f / 280f + t * (1f / 85f - 1f / 280f);
    }

    private int find(int id) {
        for (int i = 0; i < count; i++) if (ids[i] == id) return i;
        return -1;
    }

    private static boolean finite(float v) {
        return !Float.isNaN(v) && !Float.isInfinite(v);
    }
}
