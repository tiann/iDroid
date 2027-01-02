// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class MacTouchpadTest implements MacTouchpad.Output {
    private final MacTouchpad pad = new MacTouchpad(this);
    private final List<Integer> buttons = new ArrayList<>(), swipes = new ArrayList<>();
    private float moveX, moveY, wheelX, wheelY;
    private long now = 1_000_000_000L;

    @Override public void pointer(long nanos, int held, float dx, float dy) {
        if (buttons.isEmpty() ? held != 0 : buttons.get(buttons.size() - 1) != held) buttons.add(held);
        moveX += dx;
        moveY += dy;
    }

    @Override public void wheel(float dy, float dx) {
        wheelX += dx;
        wheelY += dy;
    }

    @Override public void swipe(int direction) { swipes.add(direction); }

    private void frame(int n, float x, float y, int held) {
        now += 8_000_000L;
        int[] id = new int[n];
        float[] px = new float[n], py = new float[n];
        for (int i = 0; i < n; i++) {
            id[i] = i;
            px[i] = x + 15 * i;
            py[i] = y;
        }
        pad.frame(now, n, id, px, py, held, 2000f);
    }

    private void drag(int n, float dx, float dy, int held) {
        frame(n, 30, 30, held);
        for (int i = 1; i <= 20; i++) frame(n, 30 + dx * i / 20, 30 + dy * i / 20, held);
    }

    private void lift() { frame(0, 0, 0, 0); }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private void still(String what) {
        check(moveX == 0 && moveY == 0 && wheelX == 0 && wheelY == 0, what);
    }

    public static void main(String[] args) {
        MacTouchpadTest t = new MacTouchpadTest();
        t.frame(1, 30, 30, 0);
        t.frame(1, 30.2f, 30, 0);
        t.lift();
        check(t.buttons.equals(Arrays.asList(1, 0)), "a tap clicks");
        t.still("a tap leaves the pointer");
        t.frame(1, 30, 30, 0);
        t.lift();
        check(t.buttons.equals(Arrays.asList(1, 0, 1, 0)), "two taps are two clicks");

        t = new MacTouchpadTest();
        t.frame(2, 30, 30, 0);
        t.lift();
        check(t.buttons.equals(Arrays.asList(2, 0)), "two fingers tap the right button");

        t = new MacTouchpadTest();
        t.drag(1, 20, -10, 0);
        t.lift();
        check(t.moveX > 0 && t.moveY < 0 && t.buttons.isEmpty(), "one finger moves, clicking nothing");

        t = new MacTouchpadTest();
        t.frame(1, 30, 30, 0);
        t.lift();
        t.drag(1, 20, 0, 0);
        check(t.buttons.equals(Arrays.asList(1, 0, 1)) && t.moveX > 0, "a tap and a drag hold the button");
        t.lift();
        check(t.buttons.equals(Arrays.asList(1, 0, 1, 0)), "until the finger lifts");

        t = new MacTouchpadTest();
        t.drag(1, 20, 0, 1);
        check(t.buttons.equals(Arrays.asList(1)) && t.moveX > 0, "the pressed pad drags");
        t.lift();
        check(t.buttons.equals(Arrays.asList(1, 0)), "and adds no click of a tap");
        t.frame(2, 30, 30, 1);
        t.frame(2, 30, 30, 0);
        t.lift();
        check(t.buttons.equals(Arrays.asList(1, 0, 2, 0)), "pressed with two fingers it is the right button");

        t = new MacTouchpadTest();
        t.drag(2, 0, -20, 0);
        check(t.wheelY > 0 && t.wheelX == 0 && t.moveY == 0, "fingers up advance the document");
        float before = t.wheelY;
        t.frame(1, 30, 10, 0);
        t.frame(1, 30, 8, 0);
        t.lift();
        check(t.moveY == 0, "the finger lifted last moves no pointer");
        int frames = 0;
        while (t.pad.fling(t.now += 8_000_000L)) check(++frames < 1000, "a fling ends");
        check(frames > 10 && t.wheelY > before, "a quick scroll runs on");
        check(t.buttons.isEmpty() && t.swipes.isEmpty(), "a scroll is no click and no swipe");

        t = new MacTouchpadTest();
        t.drag(2, 0, -20, 0);
        t.lift();
        t.frame(1, 30, 30, 0);
        check(!t.pad.fling(t.now + 8_000_000L), "a finger stops the fling");
        t.lift();
        check(t.buttons.isEmpty(), "without a click");

        t = new MacTouchpadTest();
        t.frame(1, 30, 30, 0);
        t.now += 8_000_000L;
        t.pad.lifting(t.now, 1, new int[]{0}, new float[]{36}, new float[]{30}, 0, 2000f);
        t.pad.frame(t.now, 0, new int[0], new float[0], new float[0], 0, 2000f);
        check(t.buttons.isEmpty() && t.moveX > 0, "a finger that moved only as it lifted is no tap");
        t = new MacTouchpadTest();
        t.frame(1, 30, 30, 0);
        t.pad.lifting(t.now, 1, new int[]{0}, new float[]{30}, new float[]{30}, 0, 2000f);
        t.lift();
        check(t.buttons.equals(Arrays.asList(1, 0)), "one that did not is");
        for (int n = 1; n <= 2; n++) {
            t = new MacTouchpadTest();
            t.frame(n, 30, 30, 0);
            t.pad.canceledLift();
            t.lift();
            check(t.buttons.isEmpty(), "a canceled contact of " + n + " is no click");
            t.frame(1, 30, 30, 0);
            t.lift();
            check(t.buttons.equals(Arrays.asList(1, 0)), "and the next tap is one");
        }
        t = new MacTouchpadTest();
        t.drag(2, 0, -20, 0);
        t.pad.canceledLift();
        t.lift();
        check(!t.pad.fling(t.now + 8_000_000L), "a canceled scroll does not run on");
        t = new MacTouchpadTest();
        t.drag(1, 20, 0, 1);
        t.pad.canceledLift();
        t.lift();
        check(t.buttons.equals(Arrays.asList(1, 0)), "a canceled press lets go");

        for (int told = 0; told < 2; told++) {
            t = new MacTouchpadTest();
            t.frame(1, 30, 30, 0);
            if (told == 1) t.pad.drop(t.now); else t.pad.cancel(t.now);
            t.pad.lifting(t.now, 1, new int[]{0}, new float[]{40}, new float[]{30}, 0, 2000f);
            t.lift();
            check(t.buttons.isEmpty(), "a finger that lifts after its gesture was canceled is no tap");
            t.frame(1, 30, 30, 0);
            t.lift();
            check(t.buttons.equals(Arrays.asList(1, 0)), "the next one is");
        }
        t = new MacTouchpadTest();
        t.drag(1, 20, 0, 1);
        t.pad.forget();
        t.moveX = 0;
        t.drag(1, 20, 0, 1);
        check(t.buttons.equals(Arrays.asList(1)) && t.moveX == 0, "a forgotten drag says nothing more");
        t.pad.down();
        t.frame(1, 30, 30, 0);
        t.lift();
        check(t.buttons.equals(Arrays.asList(1, 0)),
                "a new finger counts though the last one's lift was never told");

        float[][] ways = {{-20, 1}, {20, 1}, {1, -20}, {1, 20}};
        for (int n = 3; n <= 4; n++) for (int way = 0; way < 4; way++) {
            t = new MacTouchpadTest();
            t.drag(n, ways[way][0], ways[way][1], 0);
            t.frame(1, 30, 30, 0);
            t.frame(1, 40, 30, 0);
            t.lift();
            check(t.swipes.equals(Arrays.asList(way)), n + " fingers swipe once, way " + way);
            check(t.buttons.isEmpty(), "a swipe is no click");
            t.still("a swipe moves and scrolls nothing");
        }

        t = new MacTouchpadTest();
        t.drag(1, 5, 0, 1);
        t.pad.cancel(t.now);
        check(t.buttons.equals(Arrays.asList(1, 0)), "a cancel lets go of the button");
        t.lift();
        check(t.buttons.equals(Arrays.asList(1, 0)), "once");
        t.pad.frame(t.now, 1, new int[]{0}, new float[]{Float.NaN}, new float[]{0}, 0, 2000f);
        t.lift();
        check(t.buttons.equals(Arrays.asList(1, 0)), "a position that is no number is no finger");
        check(MacTouchpad.gain(10) < MacTouchpad.gain(150), "a fast finger goes further");
        System.out.println("MacTouchpadTest: all ok");
    }
}
