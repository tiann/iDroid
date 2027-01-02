// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Computes {@link AudioLink}'s jitter cushion, silence-hold target, catch-up bounds, and drain
 * timeout from the actual {@link android.media.AudioTrack} buffer geometry and performance mode.
 *
 * <p>Low-latency (FastMixer) tracks keep the compact 25 ms jitter cushion so haptic alignment is
 * unchanged. Non-low-latency (deep-buffer / normal-mixer) tracks consume in much larger AudioFlinger
 * bursts (often 20–43 ms, roughly {@code minFrames / 2}); targeting only 25 ms there makes
 * {@code setPlaybackRate()} speed up to drain below one mixer burst and trigger continuous
 * underruns. Raising the cushion above one mixer burst keeps deep-buffer playback steady without
 * adding latency to FastMixer devices.
 */
final class AudioTrackSizing {
    final int targetFrames;
    final int holdKeepFrames;
    final int keepBytes;
    final int maxLagBytes;
    final int drainBudgetMs;

    private AudioTrackSizing(int targetFrames, int holdKeepFrames, int keepBytes,
                             int maxLagBytes, int drainBudgetMs) {
        this.targetFrames = targetFrames;
        this.holdKeepFrames = holdKeepFrames;
        this.keepBytes = keepBytes;
        this.maxLagBytes = maxLagBytes;
        this.drainBudgetMs = drainBudgetMs;
    }

    static AudioTrackSizing compute(int rate, int frameBytes, int minFrames, int bufFrames,
                                    boolean lowLatency, int targetMs, int maxLagMs, int maxSyncMs) {
        int safeRate = Math.max(1, rate);
        int safeFrame = Math.max(1, frameBytes);
        int safeBufFrames = Math.max(1, bufFrames);
        int baseTarget = Math.max(1, (int) ((long) safeRate * targetMs / 1000L));
        int holdChunkFrames = Math.max(1, (int) ((long) safeRate * AudioIdlePolicy.HOLD_CHUNK_MS / 1000L));
        int baseHoldKeep = Math.max(holdChunkFrames,
                (int) ((long) safeRate * AudioIdlePolicy.HOLD_KEEP_MS / 1000L));

        int targetFrames;
        int holdKeepFrames;
        int drainBudgetMs;
        if (lowLatency) {
            targetFrames = Math.min(baseTarget, Math.max(1, safeBufFrames / 2));
            holdKeepFrames = Math.min(targetFrames, baseHoldKeep);
            drainBudgetMs = maxSyncMs;
        } else {
            // Android's AudioTrack.getMinBufferSize() sizes non-fast tracks to at least two
            // AudioFlinger mixer periods, so minFrames / 2 estimates one mixer pull.
            int mixerBurst = Math.max(0, minFrames / 2);
            int desiredTarget = Math.max(baseTarget, mixerBurst + baseTarget);
            int maxTarget = Math.max(1, (int) (((long) safeBufFrames * 2L) / 3L));
            targetFrames = Math.min(desiredTarget, maxTarget);
            holdKeepFrames = Math.min(targetFrames, Math.max(baseHoldKeep, mixerBurst + holdChunkFrames));
            int bufMs = (int) (((long) safeBufFrames * 1000L + safeRate - 1L) / safeRate);
            drainBudgetMs = Math.max(maxSyncMs, bufMs + 200);
        }

        long keepFrames = (long) targetFrames + Math.max(1L, (long) safeRate * 15L / 1000L);
        int keepBytes = (int) Math.min(Integer.MAX_VALUE, keepFrames * safeFrame);
        long baseLagFrames = Math.max(safeBufFrames, (long) safeRate * maxLagMs / 1000L);
        long minLagFrames = keepFrames + (long) safeRate * 60L / 1000L;
        int maxLagBytes = (int) Math.min(Integer.MAX_VALUE,
                Math.max(baseLagFrames, minLagFrames) * safeFrame);
        return new AudioTrackSizing(targetFrames, holdKeepFrames, keepBytes, maxLagBytes, drainBudgetMs);
    }
}
