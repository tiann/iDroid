// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Buffering profile, transition policy, and deadband playback-rate policy for {@link AudioLink}.
 *
 * <p>Preserves existing foreground low-latency timing (and the system-effects option) while
 * applying background buffering immediately across continuous foreground/background handoffs.
 */
final class AudioBufferPolicy {
    /** Pre-allocated AudioTrack capacity so non-low-latency tracks can grow seamlessly. */
    static final int TRACK_CAPACITY_MS = 400;
    /** Grace window after returning from background before hard-dropping queued backlog. */
    static final long PROFILE_SETTLE_MS = 20_000L;

    static final int FG_LL_BUFFER_MS = 60;
    static final int FG_LL_TARGET_MS = 25;
    static final int FG_LL_MAX_LAG_MS = 120;
    static final int FG_LL_IDLE_MS = 50;

    static final int FG_STD_BUFFER_MS = 100;
    static final int FG_STD_TARGET_MS = 45;
    static final int FG_STD_MAX_LAG_MS = 180;
    static final int FG_STD_IDLE_MS = 60;

    static final int FG_DRAIN_MS = 250;

    static final int BG_BUFFER_MS = 400;
    static final int BG_TARGET_MS = 160;
    static final int BG_MAX_LAG_MS = 700;
    static final int BG_IDLE_MS = 150;
    static final int BG_DRAIN_MS = 700;

    enum Transition {
        RESIZE_IN_PLACE,
        HANDOFF_TO_LARGE_BUFFER,
        SHRINK_AND_DEFER_REBUILD,
        REBUILD_NOW
    }

    private AudioBufferPolicy() {
    }

    static final class Profile {
        final int bufferMs;
        final int targetMs;
        final int maxLagMs;
        final int idleMs;
        final int drainMs;
        final boolean lowLatency;

        private Profile(int bufferMs, int targetMs, int maxLagMs, int idleMs, int drainMs, boolean lowLatency) {
            this.bufferMs = bufferMs;
            this.targetMs = targetMs;
            this.maxLagMs = maxLagMs;
            this.idleMs = idleMs;
            this.drainMs = drainMs;
            this.lowLatency = lowLatency;
        }

        static Profile select(boolean background, boolean systemEffects) {
            if (background) {
                return new Profile(BG_BUFFER_MS, BG_TARGET_MS, BG_MAX_LAG_MS, BG_IDLE_MS, BG_DRAIN_MS, false);
            }
            if (systemEffects) {
                return new Profile(FG_STD_BUFFER_MS, FG_STD_TARGET_MS, FG_STD_MAX_LAG_MS, FG_STD_IDLE_MS, FG_DRAIN_MS, false);
            }
            return new Profile(FG_LL_BUFFER_MS, FG_LL_TARGET_MS, FG_LL_MAX_LAG_MS, FG_LL_IDLE_MS, FG_DRAIN_MS, true);
        }
    }

    /**
     * Decides how to apply a profile change:
     * - Idle or silence-holding tracks with different low-latency modes rebuild immediately.
     * - Same low-latency mode resizes in place via {@code setBufferSizeInFrames}.
     * - Active low-latency -> background large-buffer drains the short ~25 ms tail and hands
     *   off immediately to the 400 ms track primed with real socket PCM (no silence cushion).
     * - Active background -> foreground low-latency shrinks immediately in place and defers
     *   switching back to {@code PERFORMANCE_MODE_LOW_LATENCY} until the next burst boundary.
     */
    static Transition transition(boolean trackActive, boolean holdingSilence,
                                 boolean currentLowLatency, boolean targetLowLatency) {
        if (currentLowLatency == targetLowLatency) return Transition.RESIZE_IN_PLACE;
        if (!trackActive || holdingSilence) return Transition.REBUILD_NOW;
        return currentLowLatency ? Transition.HANDOFF_TO_LARGE_BUFFER : Transition.SHRINK_AND_DEFER_REBUILD;
    }

    /** Keeps the 10 ms silence-hold refill timeout intact if a profile change occurs mid-hold. */
    static int transitionTimeoutMs(boolean holding, int holdNextWaitMs, int profileIdleMs) {
        return holding ? holdNextWaitMs : profileIdleMs;
    }

    static int alignToFrame(int bytes, int frame) {
        if (frame <= 0) return bytes;
        int rem = bytes % frame;
        return rem == 0 ? bytes : bytes + (frame - rem);
    }

    /**
     * Deadband-hysteresis playback-rate controller: keeps exact 1:1 {@code rate} inside the
     * deadband (bypassing software resampling) and applies gentle &lt;=0.15% drift correction
     * only when buffer level meaningfully diverges from target.
     */
    static int computeTargetRate(int rate, float levelFrames, int targetFrames,
                                 int currentRate, boolean background) {
        int deadband = Math.max(rate * (background ? 55 : 15) / 1000, targetFrames / 3);
        float err = levelFrames - targetFrames;
        float absErr = Math.abs(err);
        int threshold = (currentRate == rate) ? deadband : Math.max(1, deadband / 2);
        if (absErr <= threshold) return rate;
        float excess = absErr - (deadband * 0.5f);
        float norm = Math.min(1f, excess / Math.max(1f, (float) deadband));
        int steps = Math.max(1, Math.min(6, Math.round(norm * 6)));
        int stepHz = Math.max(1, rate / 4000);
        return rate + (err > 0f ? steps : -steps) * stepHz;
    }
}
