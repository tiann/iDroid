// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Host JVM unit tests for RefreshLimit: when Android holds the screen below the mode the
 * window asked for, and when a reading says nothing.
 */
public final class RefreshLimitTest {
    private static int failures;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            System.err.println("FAIL: " + msg);
            failures++;
        }
    }

    public static void main(String[] args) {
        final long s = RefreshLimit.SUSTAIN_MS;

        // A Honor 200 on the dynamic rate: asked 90, held at 60.
        RefreshLimit r = new RefreshLimit();
        check(r.update(0, 90f, 60f, true, false) == RefreshLimit.NONE, "first reading gives no verdict");
        check(r.update(s - 1, 90f, 60f, true, false) == RefreshLimit.NONE, "no verdict before the sustain");
        check(r.update(s, 90f, 60f, true, false) == 60, "held at 60 for the sustain: limit 60");
        check(r.update(s + 1000, 90f, 60f, true, false) == 60, "the verdict stays while the reading does");

        // The system's High setting: the mode follows the ask.
        r = new RefreshLimit();
        r.update(0, 90f, 90f, true, false);
        check(r.update(s, 90f, 90f, true, false) == RefreshLimit.FULL, "mode as asked: full");
        r = new RefreshLimit();
        r.update(0, 90f, 120f, true, false);
        check(r.update(s, 90f, 120f, true, false) == RefreshLimit.FULL, "mode above the ask: full");
        r = new RefreshLimit();
        r.update(0, 60f, 59.94f, true, false);
        check(r.update(s, 60f, 59.94f, true, false) == RefreshLimit.FULL, "59.94 for 60 is the ask");

        // A mode switch on its way up gives no verdict.
        r = new RefreshLimit();
        r.update(0, 120f, 60f, true, false);
        r.update(100, 120f, 90f, true, false);
        check(r.update(s, 120f, 90f, true, false) == RefreshLimit.NONE, "a new mode restarts the timing");
        r.update(200, 120f, 120f, true, false);
        check(r.update(200 + s, 120f, 120f, true, false) == RefreshLimit.FULL, "then full once it holds");

        // Readings that cannot tell start the timing again.
        r = new RefreshLimit();
        r.update(0, 90f, 60f, true, false);
        check(r.update(s, 90f, 60f, true, true) == RefreshLimit.NONE, "saver or thermal cap: no verdict");
        check(r.update(2 * s - 1, 90f, 60f, true, false) == RefreshLimit.NONE, "the cap restarted the timing");
        check(r.update(3 * s, 90f, 60f, true, false) == 60, "and the limit comes back after it");
        r = new RefreshLimit();
        r.update(0, 90f, 60f, false, false);
        check(r.update(s, 90f, 60f, false, false) == RefreshLimit.NONE, "iOS off the screen: no verdict");
        r = new RefreshLimit();
        r.update(0, 0f, 60f, true, false);
        check(r.update(s, 0f, 60f, true, false) == RefreshLimit.NONE, "no ask yet: no verdict");
        r = new RefreshLimit();
        r.update(0, 90f, 0f, true, false);
        check(r.update(s, 90f, 0f, true, false) == RefreshLimit.NONE, "no mode: no verdict");
        r = new RefreshLimit();
        r.update(0, Float.NaN, 60f, true, false);
        check(r.update(s, Float.NaN, 60f, true, false) == RefreshLimit.NONE, "NaN ask: no verdict");

        // reset() forgets the timing.
        r = new RefreshLimit();
        r.update(0, 90f, 60f, true, false);
        r.reset();
        check(r.update(s, 90f, 60f, true, false) == RefreshLimit.NONE, "reset restarts the timing");
        check(r.update(2 * s, 90f, 60f, true, false) == 60, "and the limit follows a full sustain");

        if (failures > 0) {
            System.err.println("RefreshLimitTest: " + failures + " failure(s)");
            System.exit(1);
        }
        System.out.println("RefreshLimitTest: ok");
    }
}
