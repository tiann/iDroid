// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Tells when Android holds the screen below the mode iDroid's window asked for.
 *
 * The window asks for a display mode fast enough for iOS's rate (PanelView.applyRate). Some
 * systems keep their own policy anyway: on a Honor 200 with MagicOS's dynamic refresh rate the
 * active mode stays at 60 Hz while the window asks for 90, and the system's High setting lifts
 * it. A battery saver or a thermal cap does the same on purpose, and is left out.
 *
 * Only the active mode counts, not the live render rate: an LTPO panel lowers its render rate
 * when nothing moves while its mode stays, and that is no limit. A verdict needs the same
 * reading for SUSTAIN_MS, so a mode switch on its way up (60, then 90, then 120) gives none.
 */
final class RefreshLimit {
    /** How long the mode has to stay below or at the ask before a verdict. */
    static final long SUSTAIN_MS = 5000;
    /** Returned while there is no verdict yet. */
    static final int NONE = -1;
    /** Returned once the screen has refreshed as asked for SUSTAIN_MS: no limit. */
    static final int FULL = 0;

    private static final float MIN_HZ = 30f;
    /** A mode within this of the ask is the ask (59.94 for 60, 90.0001 for 90). */
    private static final float SLACK_HZ = 1f;

    private int state = NONE;  // the reading being timed: NONE, FULL, or the limit in Hz
    private long sinceMs;

    /**
     * Feeds one reading and returns the verdict: the rate Android holds the screen at, in Hz,
     * once it has held it under the ask for SUSTAIN_MS; FULL once the screen has refreshed as
     * asked for as long; NONE otherwise. A reading that cannot tell (iOS off the screen, a
     * saver or thermal cap, no ask yet, no mode) starts the timing again.
     *
     * @param nowMs a monotonic clock in milliseconds
     * @param askedHz the refresh rate of the mode the window asked for, 0 if none yet
     * @param modeHz the refresh rate of the display's active mode
     * @param showing whether iOS's picture is on the screen
     * @param capped whether a battery saver or a thermal cap limits the rate on purpose
     */
    int update(long nowMs, float askedHz, float modeHz, boolean showing, boolean capped) {
        int reading = read(askedHz, modeHz, showing, capped);
        if (reading != state) {
            state = reading;
            sinceMs = nowMs;
            return NONE;
        }
        if (state == NONE || nowMs - sinceMs < SUSTAIN_MS) return NONE;
        return state;
    }

    /** Forgets the reading being timed: the next update starts the timing again. */
    void reset() {
        state = NONE;
    }

    private static int read(float askedHz, float modeHz, boolean showing, boolean capped) {
        if (!showing || capped) return NONE;
        if (!(askedHz >= MIN_HZ) || !(modeHz >= MIN_HZ)) return NONE;
        if (modeHz >= askedHz - SLACK_HZ) return FULL;
        return Math.round(modeHz);
    }
}
