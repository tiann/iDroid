// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public final class AudioBufferPolicyTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        // Profile selection preserves foreground defaults and expands background buffer.
        AudioBufferPolicy.Profile fgLl = AudioBufferPolicy.Profile.select(false, false);
        check(fgLl.lowLatency && fgLl.bufferMs == 60 && fgLl.targetMs == 25 && fgLl.maxLagMs == 120,
                "foreground low-latency defaults");
        AudioBufferPolicy.Profile fgStd = AudioBufferPolicy.Profile.select(false, true);
        check(!fgStd.lowLatency && fgStd.bufferMs == 100 && fgStd.targetMs == 45 && fgStd.maxLagMs == 180,
                "foreground system-effects defaults");
        AudioBufferPolicy.Profile bg = AudioBufferPolicy.Profile.select(true, false);
        check(!bg.lowLatency && bg.bufferMs == 400 && bg.targetMs == 160 && bg.maxLagMs == 700
                && bg.drainMs == 700 && bg.idleMs == 150, "background profile");
        AudioBufferPolicy.Profile bgFx = AudioBufferPolicy.Profile.select(true, true);
        check(!bgFx.lowLatency && bgFx.bufferMs == 400 && bgFx.targetMs == 160, "background profile with effects");

        // Transition policy applies background buffering immediately without inserting silence.
        check(AudioBufferPolicy.transition(true, false, false, false) == AudioBufferPolicy.Transition.RESIZE_IN_PLACE,
                "active same mode resizes in place");
        check(AudioBufferPolicy.transition(false, false, false, false) == AudioBufferPolicy.Transition.RESIZE_IN_PLACE,
                "idle same mode resizes in place");
        check(AudioBufferPolicy.transition(true, true, false, false) == AudioBufferPolicy.Transition.RESIZE_IN_PLACE,
                "holding same mode resizes in place");
        check(AudioBufferPolicy.transition(true, false, true, false) == AudioBufferPolicy.Transition.HANDOFF_TO_LARGE_BUFFER,
                "active fg-ll to bg hands off to 400 ms track");
        check(AudioBufferPolicy.transition(true, false, false, true) == AudioBufferPolicy.Transition.SHRINK_AND_DEFER_REBUILD,
                "active bg to fg-ll shrinks immediately and defers rebuild");
        check(AudioBufferPolicy.transition(false, false, true, false) == AudioBufferPolicy.Transition.REBUILD_NOW,
                "idle fg-ll to bg rebuilds immediately");
        check(AudioBufferPolicy.transition(false, false, false, true) == AudioBufferPolicy.Transition.REBUILD_NOW,
                "idle bg to fg-ll rebuilds immediately");
        check(AudioBufferPolicy.transition(true, true, true, false) == AudioBufferPolicy.Transition.REBUILD_NOW,
                "silence-hold fg-ll to bg rebuilds immediately");
        check(AudioBufferPolicy.transition(true, true, false, true) == AudioBufferPolicy.Transition.REBUILD_NOW,
                "silence-hold bg to fg-ll rebuilds immediately");

        // Transition read timeout preserves silence-hold refill cadence.
        check(AudioBufferPolicy.transitionTimeoutMs(true, 10, 150) == 10, "holding keeps 10 ms refill timeout");
        check(AudioBufferPolicy.transitionTimeoutMs(true, 4, 50) == 4, "holding keeps remaining bounded wait");
        check(AudioBufferPolicy.transitionTimeoutMs(false, 10, 150) == 150, "active uses bg idle timeout");
        check(AudioBufferPolicy.transitionTimeoutMs(false, 10, 50) == 50, "active uses fg idle timeout");

        // Frame alignment.
        check(AudioBufferPolicy.alignToFrame(100, 8) == 104, "align 100 to 8");
        check(AudioBufferPolicy.alignToFrame(96, 8) == 96, "align 96 to 8");

        // Deadband-hysteresis rate controller keeps exact 1:1 rate near target.
        int target = 48000 * 45 / 1000;
        check(AudioBufferPolicy.computeTargetRate(48000, target, target, 48000, false) == 48000, "exact target");
        check(AudioBufferPolicy.computeTargetRate(48000, target + 400, target, 48000, false) == 48000, "inside fg deadband");
        int high = AudioBufferPolicy.computeTargetRate(48000, target + 2500, target, 48000, false);
        check(high > 48000 && high <= 48072, "gentle positive correction: " + high);
        int low = AudioBufferPolicy.computeTargetRate(48000, target - 2500, target, 48000, false);
        check(low < 48000 && low >= 47928, "gentle negative correction: " + low);
        int bgTarget = 48000 * 160 / 1000;
        check(AudioBufferPolicy.computeTargetRate(48000, bgTarget + 2000, bgTarget, 48000, true) == 48000,
                "inside bg deadband");
        check(AudioBufferPolicy.computeTargetRate(48000, target + 600, target, 48024, false) == 48024
                || AudioBufferPolicy.computeTargetRate(48000, target + 600, target, 48024, false) == 48012,
                "hysteresis stays active above half deadband");

        // AudioIdlePolicy keeps foreground behavior, enforces BG_HOLD_MS in background,
        // and recomputes active deadlines when mode changes mid-hold.
        AudioIdlePolicy idle = new AudioIdlePolicy();
        check(idle.currentHoldMs() == AudioIdlePolicy.BASE_HOLD_MS, "fg base hold");
        idle.beginHold(1000L);
        check(idle.shouldKeepHolding(1099L) && !idle.shouldKeepHolding(1100L), "fg hold window");
        idle.setBackground(true);
        check(idle.currentHoldMs() == AudioIdlePolicy.BG_HOLD_MS, "bg hold raised");
        check(idle.shouldKeepHolding(2999L) && !idle.shouldKeepHolding(3000L), "extended mid-hold deadline");
        idle.setBackground(false);
        check(idle.currentHoldMs() == AudioIdlePolicy.MAX_HOLD_MS, "exit bg clamps to MAX_HOLD_MS");
        check(idle.shouldKeepHolding(1399L) && !idle.shouldKeepHolding(1400L), "shrunk mid-hold deadline");

        idle.onRealAudio(2000L);
        idle.setBackground(true);
        idle.reset();
        check(idle.currentHoldMs() == AudioIdlePolicy.BG_HOLD_MS, "reset preserves bg floor");
        idle.setBackground(false);
        idle.reset();
        check(idle.currentHoldMs() == AudioIdlePolicy.BASE_HOLD_MS, "fg reset restores BASE_HOLD_MS");

        System.out.println("AudioBufferPolicyTest: ok");
    }
}
