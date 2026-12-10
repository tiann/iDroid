// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** Timed, normalized digitizer swipe for button-driven back navigation. */
final class PanelGestures {
    interface Touch { void send(long elapsedMillis, int phase, float x, float y); }
    interface Scheduler { void after(long millis, Runnable action); }

    static void back(Touch touch, Scheduler scheduler) {
        touch.send(0, 0, 0f, .5f);
        for (int step = 1; step <= 15; ++step) {
            final int s = step;
            scheduler.after(step * 16L, () -> {
                float t = s / 15f;
                touch.send(s * 16L, 1, .75f * t, .5f);
            });
        }
        scheduler.after(241, () -> touch.send(241, 2, .75f, .5f));
    }
}
