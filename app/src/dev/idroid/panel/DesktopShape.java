// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** The bounds a desktop window is opened again at (DesktopWindow), in plain Java for the host's tests. */
final class DesktopShape {
    /** A window within this ratio of the device's shape is near enough. */
    private static final float NEAR = 1.25f;
    /** How much of the monitor's height (or width) a shaped window may take. */
    private static final float MAX_HEIGHT = 0.85f;

    private DesktopShape() {}

    /**
     * Bounds {left, top, right, bottom} of the device's shape (`aspect`, width over height of its
     * picture) below a caption of `caption` pixels, about the window's middle and within the
     * monitor; null when the window is near that shape already. Plain Java, tested on the host.
     */
    static int[] shaped(int[] window, int caption, float aspect, int[] monitor) {
        return shaped(window, caption, aspect, monitor, 0);
    }

    /**
     * As shaped above, at least minWidth wide (the caption's controls fit: DesktopControls.
     * captionWidth), taller to keep the shape, as far as the monitor allows: past MAX_HEIGHT of
     * its height the width still holds, and the picture is narrower than the window.
     */
    static int[] shaped(int[] window, int caption, float aspect, int[] monitor, int minWidth) {
        int ww = window[2] - window[0], wh = window[3] - window[1];
        int mw = monitor[2] - monitor[0], mh = monitor[3] - monitor[1];
        if (aspect <= 0 || ww <= 0 || wh <= caption || mw <= 0 || mh <= 0) return null;
        float has = (float) ww / (wh - caption);
        if (has < aspect * NEAR && has * NEAR > aspect && ww >= Math.min(minWidth, Math.round(mw * MAX_HEIGHT)))
            return null;
        int height = Math.min(wh, Math.round(mh * MAX_HEIGHT));
        int width = Math.round((height - caption) * aspect);
        if (width > mw * MAX_HEIGHT) {  // a wide device on a narrow monitor
            width = Math.round(mw * MAX_HEIGHT);
            height = Math.round(width / aspect) + caption;
        }
        if (width < minWidth) {  // a narrow device: wide enough for the caption's controls
            width = Math.min(minWidth, Math.round(mw * MAX_HEIGHT));
            height = Math.min(Math.round(mh * MAX_HEIGHT), Math.round(width / aspect) + caption);
        }
        int left = (window[0] + window[2]) / 2 - width / 2, top = (window[1] + window[3]) / 2 - height / 2;
        left = Math.max(monitor[0], Math.min(left, monitor[2] - width));
        top = Math.max(monitor[1], Math.min(top, monitor[3] - height));
        return new int[] {left, top, left + width, top + height};
    }

    /**
     * Bounds {left, top, right, bottom} of a window turned a quarter (DesktopWindow.turned): its
     * picture's width and height swapped below the same caption, at the same top left, and
     * snapped to the device's shape held the new way (aspect, width over height; none: as
     * swapped), its longer side kept, so the picture fills it: turned back, it has the size it
     * had. Only too large for the monitor turned, it is made smaller in that shape, to MAX_HEIGHT
     * of it that way; then moved onto the monitor. Null for a window or monitor of no size.
     */
    static int[] turned(int[] window, int caption, float aspect, int[] monitor) {
        int pw = window[2] - window[0], ph = window[3] - window[1] - caption;
        int mw = monitor[2] - monitor[0], mh = monitor[3] - monitor[1];
        if (pw <= 0 || ph <= 0 || mw <= 0 || mh <= caption) return null;
        int width = ph, height = pw;  // the picture's, swapped
        if (aspect > 0) {
            int longer = Math.max(width, height);
            if (aspect >= 1) {
                width = longer;
                height = Math.max(1, Math.round(longer / aspect));
            } else {
                height = longer;
                width = Math.max(1, Math.round(longer * aspect));
            }
        }
        float fitW = width <= mw ? 1f : mw * MAX_HEIGHT / width;
        float fitH = height <= mh - caption ? 1f : (mh * MAX_HEIGHT - caption) / height;
        float fit = Math.min(1f, Math.min(fitW, fitH));
        width = Math.round(width * fit);
        height = Math.round(height * fit) + caption;
        int left = Math.max(monitor[0], Math.min(window[0], monitor[2] - width));
        int top = Math.max(monitor[1], Math.min(window[1], monitor[3] - height));
        return new int[] {left, top, left + width, top + height};
    }

    /**
     * Which way up the device is held on a desktop monitor, chosen in the window's caption
     * (DesktopControls): a desktop window does not turn, so there is no following the phone.
     * Kept in preferences by name; Portrait until chosen.
     */
    static final int PORTRAIT = 0, LANDSCAPE = 1;
    private static final String[] KEYS = {"portrait", "landscape"};

    /** The quarter turns the device is held at. */
    static int turns(int orientation) {
        return orientation == LANDSCAPE ? 1 : 0;
    }

    /** The shape (width over height) of the device's picture held so, from its upright one. */
    static float aspect(float upright, int orientation) {
        return orientation == LANDSCAPE && upright > 0 ? 1 / upright : upright;
    }

    static int next(int orientation) {
        return (valid(orientation) + 1) % KEYS.length;
    }

    static String key(int orientation) {
        return KEYS[valid(orientation)];
    }

    static int parse(String key) {
        for (int i = 0; i < KEYS.length; i++) if (KEYS[i].equals(key)) return i;
        return PORTRAIT;
    }

    /**
     * iOS's interface orientation (UIInterfaceOrientation, as idroid-installd reports it:
     * 1 portrait, 2 upside down, 3 landscape right, 4 landscape left) as the quarter turns the
     * panel's picture is shown at (PanelView.quarterTurns: 1 is a quarter turn anticlockwise,
     * the way iOS's landscape right is drawn on the upright panel, as in a Landscape window);
     * -1 when not known.
     */
    static int interfaceTurns(int orientation) {
        switch (orientation) {
            case 1: return 0;
            case 2: return 2;
            case 3: return 1;
            case 4: return 3;
            default: return -1;
        }
    }

    /**
     * The way up a desktop window is turned to for the front app, for the time being (-1: none,
     * the way chosen), from following (the way it is turned to now) and iOS's interface's
     * quarter turns (interfaceTurns). The device stays held the way chosen (iOS is told so,
     * PanelView.heldQuarterTurns), and the window shows iOS's interface the way it is drawn,
     * as a phone held so does: a Portrait window turns to Landscape for an app that refuses
     * portrait, and a Landscape window to Portrait for one that refuses landscape (an iPhone's
     * Home Screen among them); each comes back when iOS turns the way chosen again. Upside down
     * is upright's shape and either landscape is Landscape's: the picture is turned in the window
     * as iOS's interface is (pictureTurns), so it always shows the right way up on the desktop.
     * Nothing known (a negative turns) changes nothing.
     */
    static int follow(int chosen, int following, int turns) {
        if (turns < 0) return following;
        int shape = (turns & 1) == 1 ? LANDSCAPE : PORTRAIT;
        return shape == chosen ? -1 : shape;
    }

    /**
     * The way the screen in front holds the device to, from the orientations it allows (a
     * UIInterfaceOrientationMask, SpringBoard's): PORTRAIT or LANDSCAPE when it allows only that
     * way (either way up of it); -1 when it allows both, or nothing is known.
     */
    static int heldTo(int allowed) {
        if (allowed <= 0) return -1;
        boolean portrait = (allowed & (MASK_PORTRAIT | MASK_UPSIDE_DOWN)) != 0;
        boolean landscape = (allowed & (MASK_LANDSCAPE_LEFT | MASK_LANDSCAPE_RIGHT)) != 0;
        if (portrait == landscape) return -1;
        return portrait ? PORTRAIT : LANDSCAPE;
    }

    /** UIInterfaceOrientationMask's bits: 1 << UIInterfaceOrientation. */
    static final int MASK_PORTRAIT = 1 << 1, MASK_UPSIDE_DOWN = 1 << 2, MASK_LANDSCAPE_RIGHT = 1 << 3,
            MASK_LANDSCAPE_LEFT = 1 << 4;

    /**
     * The quarter turns the picture is shown at in a desktop window shaped `orientation`: as
     * iOS's interface is turned (interfaceTurns) where that fits the window's shape, so
     * landscape left and upside down show the right way up too; else (not known, or the window
     * about to turn) the shape's own.
     */
    static int pictureTurns(int orientation, int interfaceTurns) {
        int shape = turns(orientation);
        return interfaceTurns >= 0 && (interfaceTurns & 1) == (shape & 1) ? interfaceTurns : shape;
    }

    /**
     * Where iOS's pointer goes for an absolute position (u, v), 0..1 across the picture of a
     * desktop window that shows the panel turned windowTurns: into out, {x, y}. A touch is placed
     * on the upright panel, but iOS places an absolute pointer on its screen as its interface
     * is turned (interfaceTurns, from interfaceTurns above): so the position is turned by the
     * difference. An iPad or an app turned with the window takes it as it is; an iPhone's Home
     * Screen, upright in a window on its side, takes it turned to the panel. Not known: as the
     * window.
     */
    static void pointer(float u, float v, int windowTurns, int interfaceTurns, float[] out) {
        int r = interfaceTurns < 0 ? 0 : (windowTurns - interfaceTurns) & 3;
        switch (r) {
            case 1:  out[0] = 1f - v; out[1] = u;      break;
            case 2:  out[0] = 1f - u; out[1] = 1f - v; break;
            case 3:  out[0] = v;      out[1] = 1f - u; break;
            default: out[0] = u;      out[1] = v;      break;
        }
    }

    /** What left does with a window's size as it stops (DesktopWindow.left). */
    static final int KEEP = 0, FORGET = 1, SAVE = 2;

    /**
     * A desktop window left at width x height: KEEP what was noted when it fills the display
     * (display, {width, height}: full screen is a way of showing the window, not a size for
     * it) or is the size this window opened at (opened, {width, height}; null if not known),
     * the system's and not the person's; FORGET it when it is a shape the app gave it (shaped,
     * {width, height} pairs); otherwise SAVE it, as the person's size.
     */
    static int left(int[] opened, int width, int height, int[][] shaped, int[] display) {
        if (display != null && display[0] == width && display[1] == height) return KEEP;
        if (opened != null && opened[0] == width && opened[1] == height) return KEEP;
        for (int[] s : shaped) if (s[0] == width && s[1] == height) return FORGET;
        return SAVE;
    }

    private static int valid(int orientation) {
        return orientation >= 0 && orientation < KEYS.length ? orientation : PORTRAIT;
    }
}
