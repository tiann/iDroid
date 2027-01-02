// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * The strip of screen left above and below the picture for Android's own edge gestures.
 *
 * Android takes the swipe up from the bottom (Home, and the app switcher with it) and the swipe
 * down from the top (the status bar) for itself, and an app cannot exclude either one:
 * setSystemGestureExclusionRects reaches the back gestures at the sides only, 200 dp an edge.
 * What an app still chooses is where its own picture ends, so the picture ends where Android's
 * gesture zone ends and the strip takes the rest. A strip shorter than the zone leaves the top
 * of the zone over the picture, and a finger that comes down there is Android's before iOS hears
 * of it, which is the swipe up from the bottom and the swipe down from the top of #87.
 *
 * The heights come from the system, never from a fixed number: the bottom is the gesture area
 * the system reports as mandatory (the place it will not let an app exclude, and the threshold
 * it recognizes the swipe in), and the top is the status bar's own height, where the pull-down
 * starts. A cap on either is a strip that stops short of what it is there to clear.
 */
final class EdgeRoom {
    private EdgeRoom() {}

    /**
     * The strip at the top: Android's status bar, where the pull-down starts, and slop past it so
     * a finger on its last row is still the strip's. Nothing when the status bar reports no height.
     */
    static int top(int statusBar, int slop) {
        if (statusBar <= 0) return 0;
        return statusBar + Math.max(0, slop);
    }

    /**
     * The strip at the bottom: the gesture area the system reports as mandatory, or, where it
     * reports none, the system gesture area, and the caller's fallback only where it reports
     * neither. Never less than the zone it was given.
     */
    static int bottom(int mandatory, int system, int fallback) {
        if (mandatory > 0) return mandatory;
        if (system > 0) return system;
        return Math.max(0, fallback);
    }
}
