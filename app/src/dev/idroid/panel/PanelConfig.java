// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;

/**
 * Built-in display geometry passed to ikernel (--panel WxH@PPI) and gpu-host (--mode WxH).
 * Defaults to iPhone14,7 (1170x2532 @ 460 ppi), with optional native Android 1:1 or custom
 * portrait resolutions selected in SettingsActivity.
 */
final class PanelConfig {
    static final int DEFAULT_WIDTH = 1170, DEFAULT_HEIGHT = 2532, DEFAULT_PPI = 460;
    static final int MIN_DIM = 320, MAX_DIM = 8192;
    static final PanelConfig DEFAULT = new PanelConfig(DEFAULT_WIDTH, DEFAULT_HEIGHT, DEFAULT_PPI);

    final int width;
    final int height;
    final int ppi;

    PanelConfig(int width, int height, int ppi) {
        this.width = width;
        this.height = height;
        this.ppi = ppi;
    }

    float aspect() {
        return (float) width / height;
    }

    String panelSpec() {
        return width + "x" + height + "@" + ppi;
    }

    String modeSpec() {
        return width + "x" + height;
    }

    /** Native portrait physical resolution of this Android device's built-in display. */
    @SuppressWarnings("deprecation")
    static PanelConfig nativePanel(Context c) {
        DisplayManager dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
        Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        int pw = 0, ph = 0;
        if (display != null) {
            Display.Mode mode = display.getMode();
            if (mode != null) {
                pw = mode.getPhysicalWidth();
                ph = mode.getPhysicalHeight();
            }
            if (pw <= 0 || ph <= 0) {
                Point p = new Point();
                display.getRealSize(p);
                pw = p.x;
                ph = p.y;
            }
        }
        if (pw <= 0 || ph <= 0) {
            DisplayMetrics m = c.getResources().getDisplayMetrics();
            pw = m.widthPixels;
            ph = m.heightPixels;
        }
        int w = Math.min(pw, ph) & ~1;
        int h = Math.max(pw, ph) & ~1;
        if (w < MIN_DIM || h < MIN_DIM || w > MAX_DIM || h > MAX_DIM) return DEFAULT;
        return new PanelConfig(w, h, nativePpi(display));
    }

    static PanelConfig customPanel(Context c, int width, int height) {
        int w = Math.max(MIN_DIM, Math.min(MAX_DIM, Math.min(width, height))) & ~1;
        int h = Math.max(MIN_DIM, Math.min(MAX_DIM, Math.max(width, height))) & ~1;
        DisplayManager dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
        Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        return new PanelConfig(w, h, nativePpi(display));
    }

    /** Effective panel geometry for the current SettingsActivity resolution preference. */
    static PanelConfig effective(Context c) {
        String mode = SettingsActivity.resolutionMode(c);
        if (SettingsActivity.RES_NATIVE.equals(mode)) return nativePanel(c);
        if (SettingsActivity.RES_CUSTOM.equals(mode)) {
            int cw = SettingsActivity.customWidth(c);
            int ch = SettingsActivity.customHeight(c);
            if (cw >= MIN_DIM && ch >= MIN_DIM) return customPanel(c, cw, ch);
        }
        return DEFAULT;
    }

    @SuppressWarnings("deprecation")
    private static int nativePpi(Display display) {
        if (display != null) {
            DisplayMetrics rm = new DisplayMetrics();
            display.getRealMetrics(rm);
            float avg = (rm.xdpi + rm.ydpi) * 0.5f;
            if (avg >= 120f && avg <= 800f) return Math.round(avg);
        }
        return DEFAULT_PPI;
    }
}
