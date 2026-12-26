// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;
import android.view.WindowInsets;
import android.view.WindowMetrics;

/**
 * A window on a desktop monitor (Samsung DeX, or another display in desktop windowing), whose
 * shape the system picks: a landscape window around an upright iPhone is mostly black bars, and
 * an app may not resize its own window. It may say where a new one opens (launch bounds), so the
 * first window, before anything has started in it, is opened again in a new task shaped like the
 * device (by way of DesktopReshape), and closed.
 *
 * The shape is the device's held the way chosen in the caption (DesktopControls). A shape the
 * person gave the window is theirs: the size it had when last left is noted for that device and
 * way up, and the window is opened at it again; the size it was opened again at is not one the
 * person gave it. Each device has its own, as the system keeps only one size for the app.
 */
final class DesktopWindow {
    /** On the intent opened again, so it is shaped only once. */
    private static final String SHAPED = "dev.idroid.panel.extra.DESKTOP_SHAPED";
    /** The size last left at, for each device and way up (left-width-phone-portrait and so on). */
    private static final String PREFS = "desktop-window", LEFT_WIDTH = "left-width-", LEFT_HEIGHT = "left-height-";
    /** The size the window was last opened again at, for each device and way up: not the person's. */
    private static final String SHAPED_WIDTH = "shaped-width-", SHAPED_HEIGHT = "shaped-height-";
    /**
     * The caption's height when last seen: a window starting has no insets yet. Until one is
     * seen, DeX's (40dp).
     */
    private static final String CAPTION = "caption";
    /** The size the window opened at, as the system gave it: not changed by the person. */
    private static final int CAPTION_DP = 40;

    private DesktopWindow() {}

    /**
     * Whether the activity is in a desktop window: on a display not the device's own (Samsung
     * DeX, or Android's desktop on a monitor). Split screen, picture-in-picture and a phone's
     * pop-up windows are not. A free-form window on the device's own screen (Android's desktop
     * windowing on a tablet or a Googlebook) is not counted yet: Android has no public call for
     * a window's mode, and it has not been tried on such a device.
     */
    static boolean onDesktop(Activity a) {
        if (Build.VERSION.SDK_INT < 30 || !a.isInMultiWindowMode() || a.isInPictureInPictureMode()) return false;
        Display d = a.getDisplay();
        return d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY;
    }

    /**
     * Whether the window fills its display: not in a window, or in one the size of the display
     * (DeX's full screen is still a window).
     */
    static boolean fillsDisplay(Activity a) {
        if (!a.isInMultiWindowMode()) return true;
        if (Build.VERSION.SDK_INT < 30) return false;
        android.view.WindowManager wm = a.getWindowManager();
        return wm.getCurrentWindowMetrics().getBounds().equals(wm.getMaximumWindowMetrics().getBounds());
    }

    /**
     * At the start of onCreate: opens the activity again in a window of the device's shape and
     * finishes this one, returning true, when this window is a desktop one of another shape that
     * the person did not give it. Only for a launch from the launcher (an intent carrying data,
     * such as an IPA to install, is not opened again) and not for a recreated activity.
     */
    static boolean reshape(Activity a, Device device, Bundle saved) {
        if (Build.VERSION.SDK_INT < 30 || saved != null) return false;
        Intent intent = a.getIntent();
        if (intent == null || intent.getBooleanExtra(SHAPED, false)) return false;
        String action = intent.getAction();
        if (action != null && !Intent.ACTION_MAIN.equals(action)) return false;
        if (intent.getData() != null || !onDesktop(a)) return false;
        WindowMetrics now = a.getWindowManager().getCurrentWindowMetrics();
        Rect bounds = now.getBounds();
        if (bounds.width() <= 0 || bounds.height() <= 0) return false;
        Rect to = boundsFor(a, now, device);
        if (to == null) return false;
        if (!openAgain(a, new Intent(intent).setClass(a, a.getClass()), to)) return false;
        android.util.Log.i("iDroid", "desktop window " + bounds + " opened again as " + to);
        return true;
    }

    /**
     * Opens a's window again as again, at to, and closes a. Through a step of its own task
     * (DesktopReshape): a window a starts itself would be in a's task, closed with it; and desktop
     * mode gives a window opened as another of the app's closes (a trampoline) that window's
     * bounds, whatever it asks for, so the bounds go on this first step, which the window opened
     * from it then inherits.
     */
    private static boolean openAgain(Activity a, Intent again, Rect to) {
        Intent step = new Intent(a, DesktopReshape.class)
                .putExtra(DesktopReshape.INTENT, again.putExtra(SHAPED, true))
                .putExtra(DesktopReshape.BOUNDS, to)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        ActivityOptions o = ActivityOptions.makeBasic().setLaunchBounds(to);
        if (a.getDisplay() != null) o.setLaunchDisplayId(a.getDisplay().getDisplayId());
        try {
            a.startActivity(step, o.toBundle());
        } catch (RuntimeException e) {
            android.util.Log.w("iDroid", "desktop window not opened again", e);
            return false;
        }
        a.finishAndRemoveTask();
        return true;
    }

    /**
     * Where a window of device's should be, from one at now's bounds: the size the person left
     * it at for this device and way up, or its shape (noted as given, not chosen: left); null
     * where now is that already.
     */
    @android.annotation.TargetApi(30)
    private static Rect boundsFor(Activity a, WindowMetrics now, Device device) {
        Rect bounds = now.getBounds();
        int orientation = DesktopControls.orientation(a, device);
        String way = key(device, orientation);
        SharedPreferences p = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int leftWidth = p.getInt(LEFT_WIDTH + way, 0), leftHeight = p.getInt(LEFT_HEIGHT + way, 0);
        if (leftWidth == bounds.width() && leftHeight == bounds.height())
            return null;  // the size it was left at: the person's
        Rect max = a.getWindowManager().getMaximumWindowMetrics().getBounds();
        if (leftWidth > 0 && leftHeight > 0) {
            // The person's size for this device, where the window is, kept on the display.
            int w = Math.min(leftWidth, max.width()), h = Math.min(leftHeight, max.height());
            int l = Math.max(max.left, Math.min(bounds.left, max.right - w));
            int t = Math.max(max.top, Math.min(bounds.top, max.bottom - h));
            return new Rect(l, t, l + w, t + h);
        }
        Rect to = shaped(a, now, p, bounds, max, aspect(device, orientation),
                DesktopControls.captionWidth(a, now, device));
        if (to != null)
            p.edit().putInt(SHAPED_WIDTH + way, to.width()).putInt(SHAPED_HEIGHT + way, to.height()).apply();
        return to;
    }

    /**
     * After a switch to device (Kernel.switchTo), in a desktop window: opens the app as device in
     * a window of its own shape where the system's window is, then closes that one; true if it
     * did. Not by clearing that window's task, as a switch did: desktop mode gives a window opened
     * as another of the app's is closing that one's bounds (see reshape), the last system's size.
     * from is the activity the switch was asked in (the system's window, or Settings').
     */
    static boolean openAs(Activity from, Device device) {
        if (Build.VERSION.SDK_INT < 30) return false;
        // Only from a system's window: with none (a setup guide instead, or nothing open), the
        // caller's own way, which clears the app's task, guide included.
        Activity where = MainActivity.window();
        if (where == null || where.isFinishing() || where.isDestroyed() || !onDesktop(where)) return false;
        WindowMetrics now = where.getWindowManager().getCurrentWindowMetrics();
        Rect to = boundsFor(where, now, device);
        if (to == null) to = now.getBounds();
        if (!openInPlaceOf(from, where, to)) return false;
        android.util.Log.i("iDroid", "desktop window " + now.getBounds() + " switched to " + device + " as " + to);
        return true;
    }

    /**
     * The iPhone or iPad was turned (DesktopControls) in a desktop window not filling its
     * display: opens the window again turned, its picture's width and height swapped and
     * snapped to the device's shape (made smaller to fit the monitor; DesktopShape.turned),
     * where this one is, and closes this one,
     * as an app cannot resize its own window; true if it did. In full screen the picture just
     * turns.
     */
    static boolean turned(Activity a, Device device) {
        if (Build.VERSION.SDK_INT < 30 || !onDesktop(a) || fillsDisplay(a)) return false;
        WindowMetrics now = a.getWindowManager().getCurrentWindowMetrics();
        Rect b = now.getBounds(), max = a.getWindowManager().getMaximumWindowMetrics().getBounds();
        int[] r = DesktopShape.turned(new int[] {b.left, b.top, b.right, b.bottom},
                caption(a, now, a.getSharedPreferences(PREFS, Context.MODE_PRIVATE)),
                aspect(device, DesktopControls.orientation(a, device)),
                new int[] {max.left, max.top, max.right, max.bottom});
        if (r == null) return false;
        Rect to = new Rect(r[0], r[1], r[2], r[3]);
        if (to.equals(b)) return false;  // as it is: not opened again for nothing
        if (!openAgain(a, new Intent(a, MainActivity.class), to)) return false;
        android.util.Log.i("iDroid", "desktop window " + now.getBounds() + " turned as " + to);
        return true;
    }

    /**
     * Opens the app's window at to, on where's display, then closes where: its bounds are given
     * while where is still open (see reshape). from starts it (where itself, or Settings').
     */
    private static boolean openInPlaceOf(Activity from, Activity where, Rect to) {
        Intent next = new Intent(from, MainActivity.class).putExtra(SHAPED, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        ActivityOptions o = ActivityOptions.makeBasic().setLaunchBounds(to);
        if (where.getDisplay() != null) o.setLaunchDisplayId(where.getDisplay().getDisplayId());
        try {
            from.startActivity(next, o.toBundle());
        } catch (RuntimeException e) {
            android.util.Log.w("iDroid", "desktop window not opened again", e);
            return false;
        }
        if (!where.isFinishing()) where.finishAndRemoveTask();
        return true;
    }

    /** The size a new window opened at, as the system gave it (left compares); null off a desktop. */
    static android.graphics.Point openedSize(Activity a) {
        if (Build.VERSION.SDK_INT < 30 || !onDesktop(a)) return null;
        Rect b = a.getWindowManager().getCurrentWindowMetrics().getBounds();
        return new android.graphics.Point(b.width(), b.height());
    }

    /** The window shaped like the device below the caption, about where it is; null: as it is. */
    private static Rect shaped(Activity a, WindowMetrics now, SharedPreferences p, Rect bounds, Rect max, float aspect,
                               int minWidth) {
        int caption = caption(a, now, p);
        int[] r = DesktopShape.shaped(new int[] {bounds.left, bounds.top, bounds.right, bounds.bottom}, caption,
                aspect, new int[] {max.left, max.top, max.right, max.bottom}, minWidth);
        return r == null ? null : new Rect(r[0], r[1], r[2], r[3]);
    }

    /** The caption's height: the window's, the last one noted, or the usual one. */
    @android.annotation.TargetApi(30)
    private static int caption(Activity a, WindowMetrics now, SharedPreferences p) {
        int caption = now.getWindowInsets().getInsets(WindowInsets.Type.captionBar()).top;
        if (caption <= 0) caption = p.getInt(CAPTION, 0);
        if (caption <= 0) caption = Math.round(CAPTION_DP * a.getResources().getDisplayMetrics().density);
        return caption;
    }

    /** The preferences' suffix for a device held one way up: "phone-portrait" and so on. */
    /**
     * Whether a desktop window of device's is the wrong way round for the way up it is to be
     * (DesktopControls.orientation): its picture wide where the shape is tall, or tall where it
     * is wide. A Mac's window shaped before macOS chose its display (MainActivity) is turned then.
     */
    static boolean wrongWay(Activity a, Device device) {
        if (Build.VERSION.SDK_INT < 30 || !onDesktop(a) || fillsDisplay(a)) return false;
        WindowMetrics now = a.getWindowManager().getCurrentWindowMetrics();
        Rect b = now.getBounds();
        int picture = b.height() - caption(a, now, a.getSharedPreferences(PREFS, Context.MODE_PRIVATE));
        float aspect = aspect(device, DesktopControls.orientation(a, device));
        return aspect > 0 && picture > 0 && (b.width() >= picture) != (aspect >= 1);
    }

    /**
     * The width over height a window of device's is shaped to, held orientation's way up: the
     * running Mac's own display where it is known (its geometry is the boot's, landscape or
     * portrait, and the monitor's or the device's), the device's shape otherwise.
     */
    private static float aspect(Device device, int orientation) {
        if (device == Device.MAC) {
            float running = BootStats.macPanelAspect(Kernel.cachedMacPanelSpec());
            if (running > 0) return running;
        }
        return DesktopShape.aspect(device.aspect, orientation);
    }

    private static String key(Device device, int orientation) {
        return device.name().toLowerCase(java.util.Locale.ROOT) + "-" + DesktopShape.key(orientation);
    }

    /**
     * At onStop: notes the size a desktop window of device's (the system it was created for, not
     * the one chosen since), held orientation's way up (the window's, not one chosen since: a
     * turn opens a window of its own, turned), is left at, taken as the person's from then on.
     */
    static void left(Activity a, Device device, int orientation, android.graphics.Point opened) {
        if (!onDesktop(a)) return;
        WindowMetrics now = a.getWindowManager().getCurrentWindowMetrics();
        Rect b = now.getBounds();
        String way = key(device, orientation);
        SharedPreferences p = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        SharedPreferences.Editor e = p.edit();
        int caption = now.getWindowInsets().getInsets(WindowInsets.Type.captionBar()).top;
        if (caption > 0) e.putInt(CAPTION, caption);
        // Still the size it opened at: the system's (another device's, a window it was opened
        // from), not one the person gave it, so what was noted stays.
        // A shape it was opened again at, for either way up, was not chosen either.
        int[][] shaped = new int[2][];
        for (int o = DesktopShape.PORTRAIT; o <= DesktopShape.LANDSCAPE; o++) {
            String k = key(device, o);
            shaped[o] = new int[] {p.getInt(SHAPED_WIDTH + k, 0), p.getInt(SHAPED_HEIGHT + k, 0)};
        }
        Rect max = a.getWindowManager().getMaximumWindowMetrics().getBounds();
        int what = DesktopShape.left(opened == null ? null : new int[] {opened.x, opened.y}, b.width(), b.height(),
                shaped, new int[] {max.width(), max.height()});
        if (what == DesktopShape.FORGET)
            e.remove(LEFT_WIDTH + way).remove(LEFT_HEIGHT + way);
        else if (what == DesktopShape.SAVE)
            e.putInt(LEFT_WIDTH + way, b.width()).putInt(LEFT_HEIGHT + way, b.height());
        e.apply();
    }
}
