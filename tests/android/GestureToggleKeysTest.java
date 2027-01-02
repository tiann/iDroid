// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Recovery must require completed short presses, never an ordinary hold, repeat or stale key-up. */
public final class GestureToggleKeysTest {
    private final GestureToggleKeys keys = new GestureToggleKeys();
    private long time = 1000;

    private void event(boolean up, boolean down, long at, boolean repeat, boolean canceled, int expected) {
        int actual = keys.handle(up, down, repeat, canceled, at);
        if (actual != expected) throw new AssertionError("expected " + expected + ", got " + actual + " at " + at);
    }

    private void tap(boolean up, int remaining) {
        event(up, true, time, false, false, -1);
        event(up, false, time + 80, false, false, remaining);
        time += 180;
    }

    private void chord(boolean firstUp, int remaining) {
        event(firstUp, true, time, false, false, -1);
        event(!firstUp, true, time + 35, false, false, -1);
        event(firstUp, false, time + 80, false, false, -1);
        event(!firstUp, false, time + 110, false, false, remaining);
        time += 200;
    }

    private void sequence(boolean up, int requested, int expected) {
        keys.configure(up ? GestureToggleKeys.UP : GestureToggleKeys.DOWN, requested);
        for (int remaining = expected - 1; remaining >= 0; remaining--) tap(up, remaining);
    }

    private void test() {
        for (boolean up : new boolean[]{true, false}) {
            int mode = up ? GestureToggleKeys.UP : GestureToggleKeys.DOWN;
            sequence(up, Integer.MIN_VALUE, 2);
            sequence(up, -3, 2);
            sequence(up, 2, 2);
            sequence(up, 10, 10);
            sequence(up, 11, 10);
            sequence(up, Integer.MAX_VALUE, 10);  // saved excessive counts remain recoverable
            keys.configure(mode, 1);  // saved values must obey the single-key minimum too
            tap(up, 1);
            tap(up, 0);
            tap(up, 1);  // toggles can immediately be reversed by another full sequence
            tap(up, 0);

            keys.configure(mode, 3);
            tap(up, 2);
            time += GestureToggleKeys.GAP_MS;
            tap(up, 2);  // slow taps start over
            tap(!up, -1);  // another key interrupts a sequence
            tap(up, 2);

            event(up, true, time, false, false, -1);
            event(up, true, time + 50, true, false, -1);  // any auto-repeat invalidates it
            event(up, false, time + 100, false, false, -1);
            time += 200;
            tap(up, 2);

            event(up, true, time, false, false, -1);
            event(up, false, time + GestureToggleKeys.SHORT_PRESS_MS + 1, false, false, -1);
            time += 450;
            tap(up, 2);  // a long press without Android repeat events still does not count

            event(up, true, time, false, false, -1);
            event(up, false, time + 40, false, true, -1);
            time += 180;
            tap(up, 2);

            chord(up, -1);  // both buttons never satisfy a single-key shortcut
            tap(up, 2);
            keys.cancel();
            event(up, false, time, false, false, -1);  // a key-up after focus loss
            tap(up, 2);
            tap(up, 1);
            tap(up, 0);
        }

        keys.configure(0, 1);  // the removed two-button setting migrates to Volume Down, at least twice
        tap(false, 1);
        chord(true, -1);
        tap(false, 1);
        tap(false, 0);
        if (GestureToggleKeys.mode(0) != GestureToggleKeys.DOWN
                || GestureToggleKeys.mode(-1) != GestureToggleKeys.DOWN
                || GestureToggleKeys.mode(GestureToggleKeys.UP) != GestureToggleKeys.UP)
            throw new AssertionError("invalid saved shortcut migration");

        keys.configure(GestureToggleKeys.UP, 2);
        tap(true, 1);
        keys.configure(GestureToggleKeys.UP, 2);  // reading unchanged settings does not reset progress
        tap(true, 0);

        tap(true, 1);
        keys.configure(GestureToggleKeys.DOWN, 2);
        tap(false, 1);  // changing the mode resets progress
        keys.configure(GestureToggleKeys.DOWN, 4);
        tap(false, 3);  // changing n resets progress

        keys.configure(GestureToggleKeys.UP, 2);
        event(true, true, time, false, false, -1);
        event(true, true, time + 1, false, false, -1);  // duplicate DOWN is not another press
        event(true, false, time + 50, false, false, 1);
        event(true, false, time + 51, false, false, -1);
        time += 50 + GestureToggleKeys.GAP_MS;
        event(true, true, time, false, false, -1);  // exact gap and duration limits are included
        event(true, false, time + GestureToggleKeys.SHORT_PRESS_MS, false, false, 0);

        if (GestureToggleKeys.clampCount(0, 0) != 2
                || GestureToggleKeys.clampCount(GestureToggleKeys.UP, -3) != 2
                || GestureToggleKeys.clampCount(GestureToggleKeys.UP, 2) != 2
                || GestureToggleKeys.clampCount(GestureToggleKeys.DOWN, 10) != 10
                || GestureToggleKeys.clampCount(GestureToggleKeys.DOWN, 1000) != 10
                || GestureToggleKeys.clampCount(GestureToggleKeys.UP, Integer.MAX_VALUE) != 10)
            throw new AssertionError("invalid count constraints");
    }

    public static void main(String[] args) { new GestureToggleKeysTest().test(); }
}
