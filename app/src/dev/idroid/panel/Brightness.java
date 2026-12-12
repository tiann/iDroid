// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.view.WindowManager;

/**
 * iOS's brightness as this window's: the brightness module of the host bridges'
 * daemon (guest/hostd/brightness.m, which has the format) writes iOS's slider, 0 to 1, as
 * it changes, and the window takes it while iOS is on the screen. Android's own setting
 * comes back when the app leaves the screen.
 */
final class Brightness implements HostBridge.Handler {
    static final String FILE = "brightness";
    /** Never darker than this: a window at 0 is too dark to find the slider again. */
    private static final float MIN = 0.1f;

    private final Activity activity;
    private long seq = -1;
    // The first level seen in a showing is not applied, only a level that differs from it:
    // what the slider has moved to. Without a backlight behind the firmware, backboardd's own
    // idea of the brightness may be anything (0 would make this screen all but black at every
    // start), and a level left from an earlier run is not this one's.
    private float baseline = Float.NaN;
    private String session;  // the daemon run the baseline is from (the file's fourth field)

    Brightness(Activity activity) {
        this.activity = activity;
    }

    @Override
    public void onText(String text) {
        String[] f = text.split("\\s+");
        if (f.length < 3 || !f[0].equals("1")) return;
        long s = Long.parseLong(f[1]);
        float level = Float.parseFloat(f[2]);
        if (s == seq || Float.isNaN(level)) return;
        seq = s;
        // A new daemon run (a new boot): its first level is where backboardd starts, not a
        // move of the slider, whatever the last run's was.
        String run = f.length > 3 ? f[3] : null;
        if (run != null && !run.equals(session)) {
            session = run;
            baseline = level;
            return;
        }
        if (Float.isNaN(baseline)) {
            baseline = level;
            return;
        }
        if (Math.abs(level - baseline) < 0.01f) return;
        baseline = -1;  // moved: every later level is the slider's
        float value = Math.max(MIN, Math.min(1f, level));
        activity.runOnUiThread(() -> {
            WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
            if (lp.screenBrightness == value) return;
            lp.screenBrightness = value;
            activity.getWindow().setAttributes(lp);
        });
    }
}
