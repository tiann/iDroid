// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Buffering, start-threshold, focus-retry, and blur-retention policy for {@link BluetoothOutput} A2DP playback. */
final class BluetoothAudioPolicy {
    /** Larger stream buffer than the default minimum to prevent background A2DP underruns. */
    static final int BUFFER_MS = 320;
    /** Smaller start threshold so short bursts start playing before suspension flushes them. */
    static final int START_THRESHOLD_MS = 30;
    /** 16-bit signed stereo PCM frame size in bytes. */
    static final int FRAME_BYTES = 4;
    /** Retry cadence for an outright failed audio focus request while PCM continues. */
    static final long FOCUS_RETRY_MS = 1000L;

    private BluetoothAudioPolicy() {
    }

    /** Computes a frame-aligned AudioTrack buffer size in bytes for the given sample rate. */
    static int bufferBytes(int rate, int minBytes) {
        int safeRate = Math.max(1, rate);
        int targetBytes = (int) Math.min(Integer.MAX_VALUE - FRAME_BYTES,
                (long) safeRate * BUFFER_MS / 1000L * FRAME_BYTES);
        int bufBytes = Math.max(Math.max(minBytes, FRAME_BYTES), targetBytes);
        int rem = bufBytes % FRAME_BYTES;
        return rem == 0 ? bufBytes : bufBytes + (FRAME_BYTES - rem);
    }

    /** Computes a bounded start threshold independent of the larger streaming buffer capacity. */
    static int startThresholdFrames(int rate, int bufferFrames) {
        int safeRate = Math.max(1, rate);
        int want = Math.max(1, safeRate * START_THRESHOLD_MS / 1000);
        int cap = Math.max(1, bufferFrames / 2);
        return Math.min(want, cap);
    }

    /** Whether an active Bluetooth output may survive focus loss until BackgroundService handoff. */
    static boolean shouldKeepOnFocusLoss(boolean isA2dp, boolean alive, boolean backgroundAudioWanted) {
        return isA2dp && alive && backgroundAudioWanted;
    }

    /** Whether a previously failed audio focus request should be retried now. */
    static boolean shouldRetryFocus(boolean hasClaim, boolean focusLostForBurst,
                                    long nowMs, long nextRetryAtMs) {
        return !hasClaim && !focusLostForBurst && nextRetryAtMs != 0L && nowMs >= nextRetryAtMs;
    }
}
