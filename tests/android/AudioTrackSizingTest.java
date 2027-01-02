// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Standalone unit test for {@link AudioTrackSizing}. Run directly with {@code javac} and {@code java}. */
public final class AudioTrackSizingTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        // Low-latency (FastMixer) track at 48 kHz stereo Float32 preserves existing 25 ms target.
        AudioTrackSizing fast = AudioTrackSizing.compute(48000, 8, 1920, 2880, true, 25, 120, 250);
        check(fast.targetFrames == 1200, "fast target: " + fast.targetFrames);
        check(fast.holdKeepFrames == 960, "fast holdKeep: " + fast.holdKeepFrames);
        check(fast.keepBytes == (1200 + 720) * 8, "fast keepBytes: " + fast.keepBytes);
        check(fast.maxLagBytes == 48000 * 120 / 1000 * 8, "fast maxLagBytes: " + fast.maxLagBytes);
        check(fast.drainBudgetMs == 250, "fast drainBudgetMs: " + fast.drainBudgetMs);

        // Low-latency track with small buffer still caps target to bufFrames / 2.
        AudioTrackSizing tinyFast = AudioTrackSizing.compute(48000, 4, 480, 1000, true, 25, 120, 250);
        check(tinyFast.targetFrames == 500, "tinyFast target: " + tinyFast.targetFrames);
        check(tinyFast.holdKeepFrames == 500, "tinyFast holdKeep: " + tinyFast.holdKeepFrames);

        // Deep-buffer track matching Redmi 13 5G (afFrameCount=1920, minFrames=3844, frame_count=7688).
        AudioTrackSizing deepLarge = AudioTrackSizing.compute(48000, 8, 3844, 7688, false, 25, 120, 250);
        check(deepLarge.targetFrames == 1922 + 1200, "deepLarge target: " + deepLarge.targetFrames);
        check(deepLarge.targetFrames > 1920, "deepLarge target exceeds 1 mixer burst");
        check(deepLarge.holdKeepFrames == 1922 + 480, "deepLarge holdKeep: " + deepLarge.holdKeepFrames);
        check(deepLarge.holdKeepFrames > 1920 && deepLarge.holdKeepFrames <= deepLarge.targetFrames,
                "deepLarge holdKeep covers 1 mixer burst and fits cushion");
        check(deepLarge.maxLagBytes >= 7688 * 8, "deepLarge maxLagBytes >= bufBytes");
        check(deepLarge.maxLagBytes > deepLarge.keepBytes, "deepLarge maxLagBytes > keepBytes");
        check(deepLarge.drainBudgetMs >= 360, "deepLarge drainBudgetMs covers buffer: " + deepLarge.drainBudgetMs);

        // Deep-buffer track when AudioTrack reports bufFrames == minFrames (3844 = 80 ms).
        AudioTrackSizing deepMin = AudioTrackSizing.compute(48000, 8, 3844, 3844, false, 25, 120, 250);
        check(deepMin.targetFrames == (3844 * 2) / 3, "deepMin target capped to 2/3 buf: " + deepMin.targetFrames);
        check(deepMin.targetFrames > 1920, "deepMin target still exceeds 1 mixer burst");
        check(deepMin.holdKeepFrames > 1920 && deepMin.holdKeepFrames <= deepMin.targetFrames,
                "deepMin holdKeep covers 1 mixer burst: " + deepMin.holdKeepFrames);
        check(deepMin.maxLagBytes >= deepMin.keepBytes + (48000 * 60 / 1000) * 8,
                "deepMin maxLagBytes keeps 60 ms slack above keepBytes");
        check(deepMin.drainBudgetMs >= 280, "deepMin drainBudgetMs: " + deepMin.drainBudgetMs);

        // Deep-buffer track with 2048-frame mixer period (42.7 ms, minFrames=4096, bufFrames=4096).
        AudioTrackSizing deep2048 = AudioTrackSizing.compute(48000, 8, 4096, 4096, false, 25, 120, 250);
        check(deep2048.targetFrames > 2048 && deep2048.targetFrames <= (4096 * 2) / 3,
                "deep2048 target: " + deep2048.targetFrames);
        check(deep2048.holdKeepFrames > 2048 && deep2048.holdKeepFrames <= deep2048.targetFrames,
                "deep2048 holdKeep: " + deep2048.holdKeepFrames);

        // High sample rate (192 kHz, stereo Float32) stays overflow-free and ordered.
        AudioTrackSizing hiRate = AudioTrackSizing.compute(192000, 8, 15360, 30720, false, 25, 120, 250);
        check(hiRate.targetFrames == 7680 + 4800, "hiRate target: " + hiRate.targetFrames);
        check(hiRate.holdKeepFrames > 7680 && hiRate.holdKeepFrames <= hiRate.targetFrames,
                "hiRate holdKeep: " + hiRate.holdKeepFrames);
        check(hiRate.keepBytes > 0 && hiRate.maxLagBytes > hiRate.keepBytes,
                "hiRate byte bounds overflow-free");

        // Tiny degenerate buffer never yields zero or out-of-range frames.
        AudioTrackSizing tiny = AudioTrackSizing.compute(8000, 2, 1, 1, false, 25, 120, 250);
        check(tiny.targetFrames == 1 && tiny.holdKeepFrames == 1, "tiny bounds safe");

        System.out.println("AudioTrackSizingTest: ok");
    }
}
