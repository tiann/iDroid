// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * The strips that keep Android's gestures off the picture's edges are as tall as the zones the
 * system reports, and never shorter (#87). Run directly with {@code javac} and {@code java}.
 */
public final class EdgeRoomTest {
    private static void check(String what, int want, int got) {
        if (want != got) throw new AssertionError(what + ": want " + want + ", got " + got);
    }

    public static void main(String[] args) {
        int dp = 3;  // a 480 dpi screen, the way MainActivity passes these in pixels

        // The pull-down starts in the status bar, so the strip is that bar and the slop after it,
        // however tall the bar is: a bar taller than the 28 dp the strip used to stop at keeps its
        // height.
        check("24 dp bar", 24 * dp + 4 * dp, EdgeRoom.top(24 * dp, 4 * dp));
        check("36 dp bar", 36 * dp + 4 * dp, EdgeRoom.top(36 * dp, 4 * dp));
        check("48 dp bar", 48 * dp + 4 * dp, EdgeRoom.top(48 * dp, 4 * dp));
        check("no bar", 0, EdgeRoom.top(0, 4 * dp));
        check("no slop", 24 * dp, EdgeRoom.top(24 * dp, 0));

        // The home gesture zone is as tall as the system says, up to the whole screen if it says
        // so: a zone of 40 dp used to leave 16 dp of it over the picture.
        check("40 dp zone", 40 * dp, EdgeRoom.bottom(40 * dp, 40 * dp, 16 * dp));
        check("24 dp zone", 24 * dp, EdgeRoom.bottom(24 * dp, 24 * dp, 16 * dp));
        check("system zone where none is mandatory", 32 * dp, EdgeRoom.bottom(0, 32 * dp, 16 * dp));
        check("nothing reported", 16 * dp, EdgeRoom.bottom(0, 0, 16 * dp));
        check("nothing reported, no fallback", 0, EdgeRoom.bottom(0, 0, 0));

        // Whatever the zone is, the strip clears all of it.
        for (int zone = 8 * dp; zone <= 96 * dp; zone += 2) {
            if (EdgeRoom.bottom(zone, 0, 16 * dp) < zone) {
                throw new AssertionError("a " + zone + " px zone is not cleared");
            }
        }

        System.out.println("EdgeRoomTest passed: both strips are the zones the system reports");
    }
}
