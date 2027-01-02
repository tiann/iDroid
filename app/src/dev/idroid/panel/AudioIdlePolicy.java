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
    /** Maximum silence-hold window reached during rapid burst/gap churn on fast-start tracks. */
    static final int MAX_HOLD_MS = 400;
    /** Start duration above which AudioTrack.play() is treated as a slow Binder/HAL restart. */
    static final int SLOW_START_MS = 80;
    /** Minimum silence-hold window once a slow AudioTrack.play() restart has been observed. */
    static final int SLOW_START_BASE_HOLD_MS = 400;
    /** Maximum silence-hold window on non-low-latency or slow-start tracks to absorb burst gaps. */
    static final int SLOW_START_MAX_HOLD_MS = 2000;
    /** If audio resumes within this window after a stop, escalate the next hold duration. */
    static final int CHURN_WINDOW_MS = 2000;
    /** Continuous uninterrupted playback required to decay the hold duration one step down. */
    static final int STABLE_PLAY_MS = 5000;
    /** Target silence chunk written per hold step to keep AudioFlinger fed without underruns. */
    static final int HOLD_CHUNK_MS = 10;
    /** Upper bound on queued silence kept ahead of the playback head while holding. */
    static final int HOLD_KEEP_MS = 20;

    private long baseHoldMs = BASE_HOLD_MS;
    private long maxHoldMs = MAX_HOLD_MS;
    private long holdMs = BASE_HOLD_MS;
    private boolean holding;
    private long holdStartMs;
    private long holdDeadlineMs;
    private boolean burstRetired;
    private boolean hasStopped;
    private long lastStopMs;
    private boolean activeTiming;
    private long activeSinceMs;

    long currentHoldMs() {
        return holdMs;
    }

    /** Adapts the hold ceiling for tracks whose mixer/restart path is not low-latency. */
    void configure(boolean lowLatency) {
        baseHoldMs = BASE_HOLD_MS;
        maxHoldMs = lowLatency ? MAX_HOLD_MS : SLOW_START_MAX_HOLD_MS;
        if (holdMs < baseHoldMs) holdMs = baseHoldMs;
        if (holdMs > maxHoldMs) holdMs = maxHoldMs;
    }

    /** Records AudioTrack.play() wall time; slow Binder starts raise the hold floor and ceiling. */
    void onTrackStarted(long startDurationMs) {
        if (startDurationMs >= SLOW_START_MS) {
            baseHoldMs = Math.max(baseHoldMs, SLOW_START_BASE_HOLD_MS);
            maxHoldMs = Math.max(maxHoldMs, SLOW_START_MAX_HOLD_MS);
            if (holdMs < baseHoldMs) holdMs = baseHoldMs;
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
            holdDeadlineMs = nowMs + holdMs;
            burstRetired = false;
            activeTiming = false;
        }
        return holdDeadlineMs;
    }

    boolean shouldKeepHolding(long nowMs) {
        return holding && nowMs < holdDeadlineMs;
    }

    /**
     * Whether the logical playback burst (reported {@code playing()} state and audio focus claim)
     * should end now while an extended AudioTrack keepalive continues past {@link #MAX_HOLD_MS}.
     * Returns {@code true} at most once per hold window.
     */
    boolean shouldRetireBurst(long nowMs) {
        if (!holding || burstRetired) return false;
        if (nowMs - holdStartMs >= MAX_HOLD_MS) {
            burstRetired = true;
            return true;
        }
        return false;
    }

    /** Returns a bounded socket read timeout in milliseconds while waiting inside a hold window. */
    int nextWaitMs(long nowMs, int maxWaitMs) {
        int cap = Math.max(1, maxWaitMs);
        if (!holding) return cap;
        long remaining = holdDeadlineMs - nowMs;
        if (!burstRetired && holdDeadlineMs - holdStartMs > MAX_HOLD_MS) {
            long untilRetire = (holdStartMs + MAX_HOLD_MS) - nowMs;
            if (untilRetire < remaining) remaining = untilRetire;
        }
        if (remaining <= 0) return 1;
        return (int) Math.min(cap, remaining);
    }

    /** Updates adaptive state when real PCM samples arrive from the guest audio socket. */
    void onRealAudio(long nowMs) {
        if (holding) {
            holding = false;
            holdStartMs = 0;
            holdDeadlineMs = 0;
            burstRetired = false;
            holdMs = Math.min(maxHoldMs, holdMs * 2L);
            activeSinceMs = nowMs;
            activeTiming = true;
            return;
        }
        if (hasStopped) {
            long sinceStop = nowMs - lastStopMs;
            if (sinceStop >= 0 && sinceStop <= CHURN_WINDOW_MS) {
                holdMs = Math.min(maxHoldMs, holdMs * 2L);
            } else {
                holdMs = baseHoldMs;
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
        if (activeMs >= STABLE_PLAY_MS && holdMs > baseHoldMs) {
            holdMs = Math.max(baseHoldMs, holdMs / 2L);
            activeSinceMs = nowMs;
        }
    }

    /** Records that the AudioTrack was stopped after the hold window expired or on EOF. */
    void onStopped(long nowMs) {
        holding = false;
        holdStartMs = 0;
        holdDeadlineMs = 0;
        burstRetired = false;
        activeTiming = false;
        hasStopped = true;
        lastStopMs = nowMs;
    }

    /** Resets all policy state for a freshly opened AudioTrack connection. */
    void reset() {
        baseHoldMs = BASE_HOLD_MS;
        maxHoldMs = MAX_HOLD_MS;
        holdMs = BASE_HOLD_MS;
        holding = false;
        holdStartMs = 0;
        holdDeadlineMs = 0;
        burstRetired = false;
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
