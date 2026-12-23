// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Adaptive silence-hold policy for {@link AudioLink}.
 *
 * <p>Prevents rapid {@code AudioTrack.stop()/start()} churn (and OEM scheduler resets such as
 * {@code reScheduleCpu()}) across brief inter-burst gaps during multitasking, while still stopping
 * the track promptly on genuine silence to avoid idle AudioFlinger activity and battery draw.
 */
final class AudioIdlePolicy {
    /** Initial silence-hold window after the real audio tail drains before stopping the track. */
    static final int BASE_HOLD_MS = 100;
    /** Maximum silence-hold window reached during rapid burst/gap churn. */
    static final int MAX_HOLD_MS = 400;
    /** Minimum silence-hold window while the panel is in the background. */
    static final int BG_HOLD_MS = 2000;
    /** If audio resumes within this window after a stop, escalate the next hold duration. */
    static final int CHURN_WINDOW_MS = 2000;
    /** Continuous uninterrupted playback required to decay the hold duration one step down. */
    static final int STABLE_PLAY_MS = 5000;
    /** Target silence chunk written per hold step to keep AudioFlinger fed without underruns. */
    static final int HOLD_CHUNK_MS = 10;
    /** Upper bound on queued silence kept ahead of the playback head while holding. */
    static final int HOLD_KEEP_MS = 20;

    private long holdMs = BASE_HOLD_MS;
    private boolean background;
    private boolean holding;
    private long holdStartMs;
    private long holdDeadlineMs;
    private boolean hasStopped;
    private long lastStopMs;
    private boolean activeTiming;
    private long activeSinceMs;

    long currentHoldMs() {
        return effectiveHoldMs();
    }

    private long effectiveHoldMs() {
        return background ? Math.max(holdMs, BG_HOLD_MS) : holdMs;
    }

    void setBackground(boolean background) {
        this.background = background;
        if (background) {
            holdMs = Math.max(holdMs, BG_HOLD_MS);
        } else {
            holdMs = Math.min(holdMs, MAX_HOLD_MS);
        }
        if (holding) {
            holdDeadlineMs = holdStartMs + effectiveHoldMs();
        }
    }

    boolean isHolding() {
        return holding;
    }

    /**
     * Starts (or returns the active) silence-hold deadline once the real audio tail has drained.
     * Repeated calls while already holding do not extend the deadline.
     */
    long beginHold(long nowMs) {
        if (!holding) {
            holding = true;
            holdStartMs = nowMs;
            holdDeadlineMs = nowMs + effectiveHoldMs();
            activeTiming = false;
        }
        return holdDeadlineMs;
    }

    boolean shouldKeepHolding(long nowMs) {
        return holding && nowMs < holdDeadlineMs;
    }

    /** Returns a bounded socket read timeout in milliseconds while waiting inside a hold window. */
    int nextWaitMs(long nowMs, int maxWaitMs) {
        int cap = Math.max(1, maxWaitMs);
        if (!holding) return cap;
        long remaining = holdDeadlineMs - nowMs;
        if (remaining <= 0) return 1;
        return (int) Math.min(cap, remaining);
    }

    /** Updates adaptive state when real PCM samples arrive from the guest audio socket. */
    void onRealAudio(long nowMs) {
        long floor = background ? BG_HOLD_MS : BASE_HOLD_MS;
        long cap = background ? BG_HOLD_MS : MAX_HOLD_MS;
        if (holding) {
            holding = false;
            holdStartMs = 0;
            holdDeadlineMs = 0;
            holdMs = Math.max(floor, Math.min(cap, holdMs * 2L));
            activeSinceMs = nowMs;
            activeTiming = true;
            return;
        }
        if (hasStopped) {
            long sinceStop = nowMs - lastStopMs;
            if (sinceStop >= 0 && sinceStop <= CHURN_WINDOW_MS) {
                holdMs = Math.max(floor, Math.min(cap, holdMs * 2L));
            } else {
                holdMs = floor;
            }
            hasStopped = false;
            activeSinceMs = nowMs;
            activeTiming = true;
            return;
        }
        if (!activeTiming) {
            activeSinceMs = nowMs;
            activeTiming = true;
            return;
        }
        long activeMs = nowMs - activeSinceMs;
        if (activeMs >= STABLE_PLAY_MS && holdMs > floor) {
            holdMs = Math.max(floor, holdMs / 2L);
            activeSinceMs = nowMs;
        }
    }

    /** Records that the AudioTrack was stopped after the hold window expired or on EOF. */
    void onStopped(long nowMs) {
        holding = false;
        holdStartMs = 0;
        holdDeadlineMs = 0;
        activeTiming = false;
        hasStopped = true;
        lastStopMs = nowMs;
    }

    /** Resets all policy state for a freshly opened AudioTrack connection. */
    void reset() {
        holdMs = background ? BG_HOLD_MS : BASE_HOLD_MS;
        holding = false;
        holdStartMs = 0;
        holdDeadlineMs = 0;
        hasStopped = false;
        lastStopMs = 0;
        activeTiming = false;
        activeSinceMs = 0;
    }

    /**
     * Computes how many zero-PCM frames to append during a silence hold so queued frames stay
     * topped up to {@code keepFrames} (bounded by the caller's cushion buffer).
     */
    static int silencePadFrames(long aheadFrames, int keepFrames) {
        if (keepFrames <= 0) return 0;
        long clampedAhead = Math.max(0L, aheadFrames);
        if (clampedAhead >= keepFrames) return 0;
        return (int) Math.min(keepFrames, keepFrames - clampedAhead);
    }

    /** Returns whether any real (non-silence) PCM frame is still ahead of the playback head. */
    static boolean isRealAudioRemaining(long realEndFrame, long playedFrames) {
        return realEndFrame > playedFrames;
    }
}
