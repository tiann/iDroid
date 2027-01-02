// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Counts completed, rapid short presses, independently of the guest's volume key events. */
final class GestureToggleKeys {
    // Keep the saved single-key values; the removed two-button mode (0) becomes Volume Down.
    static final int UP = 1, DOWN = 2;
    static final int SHORT_PRESS_MS = 300, GAP_MS = 600;
    static final int DEFAULT_COUNT = 3, MAX_COUNT = 10;

    private int mode = DOWN, target = DEFAULT_COUNT, count;
    private boolean upHeld, downHeld, candidate, invalid;
    private long started, lastRelease = -1;

    static int mode(int saved) { return saved == UP ? UP : DOWN; }

    static int minimum(int mode) { return 2; }

    static int clampCount(int mode, int count) {
        return Math.max(minimum(mode), Math.min(MAX_COUNT, count));
    }

    void configure(int mode, int target) {
        mode = mode(mode);
        target = clampCount(mode, target);
        if (this.mode == mode && this.target == target) return;
        this.mode = mode;
        this.target = target;
        cancel();
    }

    /** -1: no short press, otherwise how many more presses are needed (0 toggles). */
    int handle(boolean up, boolean down, boolean repeat, boolean canceled, long time) {
        boolean held = up ? upHeld : downHeld;
        if (repeat || canceled) {
            invalid = true;
            clearCount();
        }
        if (held == down) return -1;
        boolean anyHeld = upHeld || downHeld;
        if (up) upHeld = down; else downHeld = down;
        if (down) {
            if (!anyHeld) {
                if (lastRelease >= 0 && (time < lastRelease || time - lastRelease > GAP_MS)) clearCount();
                started = time;
                invalid = repeat || canceled;
                candidate = mode == (up ? UP : DOWN);
            } else {
                invalid = true;  // a chord is never a single-key shortcut
            }
            return -1;
        }
        if (upHeld || downHeld) return -1;
        if (invalid || !candidate || time < started || time - started > SHORT_PRESS_MS) {
            clearCount();
            return -1;
        }
        lastRelease = time;
        int remaining = target - ++count;
        if (remaining == 0) clearCount();
        return remaining;
    }

    private void clearCount() { count = 0; lastRelease = -1; }

    void cancel() {
        clearCount();
        upHeld = downHeld = candidate = invalid = false;
    }
}
