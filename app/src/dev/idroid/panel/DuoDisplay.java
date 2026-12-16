// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;

/**
 * The iPhone Duo's two panels (the device tree's display0 and display1): the outer one,
 * 1398 x 2034, and the inner one it unfolds to, 2007 x 2853, both at 460 pixels an inch and @3x.
 * iOS has both from boot on (fwprep's identity) and moves to the one the hinge says
 * (MainActivity tells it the foldable's hinge and screen in use, DuoHinge), as the Duo does.
 * Each keeps the Duo's own size: SpringBoard knows the Duo's screens by their sizes in points
 * (SpringBoardHome's screen type, from the main screen's), and lays out its Home Screen, Dock
 * and status bar for them; a panel of the Android screen's shape is another screen to it, laid
 * out for no device at all. The Android screens' shapes are within a percent of the panels'.
 */
final class DuoDisplay {
    static final int[] OUTER = {1398, 2034}, INNER = {2007, 2853};
    /**
     * The panels' widths in inches (460 pixels an inch) and in points, the measures the screen in
     * use's shorter side is held against.
     */
    private static final float OUTER_INCHES = 1398 / 460f, INNER_INCHES = 2007 / 460f;
    private static final int OUTER_POINTS = 466, INNER_POINTS = 669;

    private DuoDisplay() {}

    /**
     * Whether the screen in use is the unfolded one: nearer in width to the inner panel than to
     * the outer. Its width is taken in inches, its pixels over its pixels an inch; where those
     * are not known, in points at the device's own density (DENSITY_DEVICE_STABLE). Neither
     * moves with Android's display size, which lays the screen out at another density (a Xiaomi
     * 18 Fold's unfolded screen, 1672 pixels across, is 608 points at its own 440 dpi, 557 at
     * 480).
     */
    static boolean onUnfoldedScreen(Context c) {
        DisplayManager dm = c.getSystemService(DisplayManager.class);
        Display shown = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        DisplayMetrics m = new DisplayMetrics();
        if (shown != null) shown.getRealMetrics(m);
        else m = c.getResources().getDisplayMetrics();
        Display.Mode mode = shown != null ? shown.getMode() : null;
        float dpi = (m.xdpi + m.ydpi) / 2f;
        if (mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0 && dpi > 0f)
            return Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight()) / dpi * 2 > OUTER_INCHES + INNER_INCHES;
        int density = DisplayMetrics.DENSITY_DEVICE_STABLE > 0 ? DisplayMetrics.DENSITY_DEVICE_STABLE : m.densityDpi;
        if (density <= 0) return false;
        float smallest = Math.min(m.widthPixels, m.heightPixels) * 160f / density;
        return smallest * 2 > OUTER_POINTS + INNER_POINTS;
    }

    /** The panel iOS shows now: the inner one on the unfolded screen, the outer one on the folded. */
    static int[] shown(Context c) {
        return onUnfoldedScreen(c) ? INNER : OUTER;
    }

    /**
     * The device's quarter turns (as MotionSensors takes them) for the Android screen's, with
     * the inner panel shown. The Duo's inner panel is mounted a quarter turn from the device (the
     * device tree's display1 has display-rotation 270): held upright and open like a book, the
     * device is upright and the panel lies on its side, wide. An unfolded Android screen held
     * the same way is a quarter turn from its own natural (portrait) way up.
     */
    static int deviceTurns(Context c, int screenTurns) {
        return onUnfoldedScreen(c) ? (screenTurns + 1) & 3 : screenTurns;
    }
}
