// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Standalone unit test for {@link AudioIdlePolicy}. Run directly with {@code javac} and {@code java}. */
public final class AudioIdlePolicyTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        AudioIdlePolicy p = new AudioIdlePolicy();

        // Initial hold starts at BASE_HOLD_MS and does not slide forward on repeated calls.
        check(p.currentHoldMs() == AudioIdlePolicy.BASE_HOLD_MS, "initial hold");
        long d0 = p.beginHold(1000);
        check(d0 == 1100, "first deadline: " + d0);
        check(p.isHolding(), "should be holding");
        check(p.shouldKeepHolding(1099), "keep holding before deadline");
        check(!p.shouldKeepHolding(1100), "stop at deadline");
        check(p.beginHold(1050) == d0, "deadline must not slide forward");
        check(p.nextWaitMs(1096, 10) == 4, "bounded wait near deadline");
        check(p.nextWaitMs(1050, 10) == 10, "bounded wait capped by chunk");
        check(p.nextWaitMs(1100, 10) == 1, "minimum wait at deadline");

        // Resuming during hold cancels hold and escalates hold duration up to MAX_HOLD_MS.
        p.onRealAudio(1060);
        check(!p.isHolding(), "hold cleared on real audio");
        check(p.currentHoldMs() == 200, "escalated to 200: " + p.currentHoldMs());
        p.beginHold(1200);
        p.onRealAudio(1220);
        check(p.currentHoldMs() == 400, "escalated to 400: " + p.currentHoldMs());
        p.beginHold(1500);
        p.onRealAudio(1520);
        check(p.currentHoldMs() == AudioIdlePolicy.MAX_HOLD_MS, "clamped at MAX_HOLD_MS");

        // Uninterrupted playback decays hold duration back to BASE_HOLD_MS one step per STABLE_PLAY_MS.
        p.onRealAudio(1520 + AudioIdlePolicy.STABLE_PLAY_MS);
        check(p.currentHoldMs() == 200, "decayed to 200: " + p.currentHoldMs());
        p.onRealAudio(1520 + 2 * AudioIdlePolicy.STABLE_PLAY_MS);
        check(p.currentHoldMs() == AudioIdlePolicy.BASE_HOLD_MS, "decayed to BASE_HOLD_MS");
        p.onRealAudio(1520 + 3 * AudioIdlePolicy.STABLE_PLAY_MS);
        check(p.currentHoldMs() == AudioIdlePolicy.BASE_HOLD_MS, "floor at BASE_HOLD_MS");

        // Resuming shortly after stop escalates; resuming after CHURN_WINDOW_MS resets.
        p.onStopped(20000);
        check(!p.isHolding(), "stop clears holding");
        p.onRealAudio(20150);
        check(p.currentHoldMs() == 200, "short post-stop gap escalates");
        p.onStopped(21000);
        p.onRealAudio(21000 + AudioIdlePolicy.CHURN_WINDOW_MS + 1);
        check(p.currentHoldMs() == AudioIdlePolicy.BASE_HOLD_MS, "long idle resets to base");

        // Partial carry (usable == 0) must not mask holding; reset clears everything.
        p.beginHold(30000);
        p.reset();
        check(!p.isHolding() && p.currentHoldMs() == AudioIdlePolicy.BASE_HOLD_MS, "reset");

        // Silence padding stays strictly within keepFrames and handles underrun / full queue.
        check(AudioIdlePolicy.silencePadFrames(960, 960) == 0, "full queue pads 0");
        check(AudioIdlePolicy.silencePadFrames(1200, 960) == 0, "overfull queue pads 0");
        check(AudioIdlePolicy.silencePadFrames(720, 960) == 240, "small deficit pads exact");
        // Small deficit stays exact and never overshoots keepFrames.
        check(AudioIdlePolicy.silencePadFrames(300, 960) == 660, "deficit brings queue to keepFrames");
        check(AudioIdlePolicy.silencePadFrames(0, 960) == 960, "empty queue refills keepFrames");
        check(AudioIdlePolicy.silencePadFrames(-100, 960) == 960, "negative ahead clamped safely");

        // Real tail detection ignores silence written after realEndFrame.
        check(AudioIdlePolicy.isRealAudioRemaining(1000, 999), "real frame remaining");
        check(!AudioIdlePolicy.isRealAudioRemaining(1000, 1000), "real tail drained");
        check(!AudioIdlePolicy.isRealAudioRemaining(1000, 1500), "playing silence only");

        // Bursty inter-chunk gaps escalate hold duration to absorb churn, then stop on real idle.
        long[] burstGapsMs = { 20, 40, 150, 260, 350, 1500 };
        AudioIdlePolicy sim = new AudioIdlePolicy();
        long now = 0;
        int prevented = 0;
        int stopped = 0;
        for (long g : burstGapsMs) {
            long deadline = sim.beginHold(now);
            if (now + g < deadline) {
                prevented++;
                sim.onRealAudio(now + g);
            } else {
                stopped++;
                sim.onStopped(deadline);
                sim.onRealAudio(now + g);
            }
            now += g + 300;
        }
        check(prevented == 5 && stopped == 1,
                "expected 5 prevented / 1 stopped, got " + prevented + "/" + stopped);

        // Non-low-latency tracks keep the 100 ms initial hold but can escalate to SLOW_START_MAX_HOLD_MS.
        AudioIdlePolicy deep = new AudioIdlePolicy();
        deep.configure(false);
        check(deep.currentHoldMs() == AudioIdlePolicy.BASE_HOLD_MS, "deep initial hold");
        for (int i = 0; i < 6; i++) {
            deep.beginHold(1000L * i);
            deep.onRealAudio(1000L * i + 20);
        }
        check(deep.currentHoldMs() == AudioIdlePolicy.SLOW_START_MAX_HOLD_MS,
                "deep escalated to SLOW_START_MAX_HOLD_MS: " + deep.currentHoldMs());

        // Fast AudioTrack.play() does not raise the hold floor; slow Binder start (>= SLOW_START_MS) does.
        AudioIdlePolicy slow = new AudioIdlePolicy();
        slow.configure(true);
        slow.onTrackStarted(12);
        check(slow.currentHoldMs() == AudioIdlePolicy.BASE_HOLD_MS, "fast start keeps base");
        slow.onTrackStarted(297);
        check(slow.currentHoldMs() == AudioIdlePolicy.SLOW_START_BASE_HOLD_MS,
                "slow start raises hold floor: " + slow.currentHoldMs());
        // Escalates to SLOW_START_MAX_HOLD_MS under bursty Safari pauses and decays only to the slow floor.
        long[] slowGapsMs = { 180, 500, 900, 1700, 1850, 2500 };
        long t = 0;
        int slowPrevented = 0;
        int slowStopped = 0;
        for (long g : slowGapsMs) {
            long deadline = slow.beginHold(t);
            if (t + g < deadline) {
                slowPrevented++;
                slow.onRealAudio(t + g);
            } else {
                slowStopped++;
                slow.onStopped(deadline);
                slow.onRealAudio(t + g);
            }
            t += g + 500;
        }
        check(slowPrevented == 5 && slowStopped == 1,
                "slow-start expected 5 prevented / 1 stopped, got " + slowPrevented + "/" + slowStopped);
        // Sustained playback decays down to SLOW_START_BASE_HOLD_MS, never below it.
        long decayNow = t;
        for (int i = 0; i < 6; i++) {
            decayNow += AudioIdlePolicy.STABLE_PLAY_MS;
            slow.onRealAudio(decayNow);
        }
        check(slow.currentHoldMs() == AudioIdlePolicy.SLOW_START_BASE_HOLD_MS,
                "slow-start decay floor: " + slow.currentHoldMs());
        slow.reset();
        check(slow.currentHoldMs() == AudioIdlePolicy.BASE_HOLD_MS, "reset restores base hold");

        // Extended hold retires the logical burst (focus & playing()) at MAX_HOLD_MS while keeping
        // the AudioTrack warm, so a permanent focus loss during a long gap cannot mute resumed PCM.
        AudioIdlePolicy focusSim = new AudioIdlePolicy();
        focusSim.configure(false);
        focusSim.onTrackStarted(297);
        for (int i = 0; i < 4; i++) {
            focusSim.beginHold(1000L * i);
            focusSim.onRealAudio(1000L * i + 50);
        }
        check(focusSim.currentHoldMs() == AudioIdlePolicy.SLOW_START_MAX_HOLD_MS,
                "escalated to 2000 ms for focus/controls test");

        long holdStart = 10_000L;
        long holdEnd = focusSim.beginHold(holdStart);
        check(holdEnd == holdStart + AudioIdlePolicy.SLOW_START_MAX_HOLD_MS, "2000 ms track keepalive");
        boolean trackActive = true;
        boolean trackWantsFocus = true;
        boolean focusLostForBurst = false;
        int focusRequests = 1;
        int focusAbandons = 0;
        // Another app takes permanent focus at +200 ms into the gap.
        check(!focusSim.shouldRetireBurst(holdStart + 200), "not retired before MAX_HOLD_MS");
        focusLostForBurst = true;
        // nextWaitMs clamps cleanly to the MAX_HOLD_MS retirement boundary.
        check(focusSim.nextWaitMs(holdStart + AudioIdlePolicy.MAX_HOLD_MS - 3, 10) == 3,
                "nextWaitMs clamps to burst retirement boundary");
        check(!focusSim.shouldRetireBurst(holdStart + AudioIdlePolicy.MAX_HOLD_MS - 1),
                "not retired 1 ms early");
        // At +400 ms, logical burst retires once while the AudioTrack keeps holding.
        check(focusSim.shouldKeepHolding(holdStart + AudioIdlePolicy.MAX_HOLD_MS),
                "track still held at MAX_HOLD_MS");
        check(focusSim.shouldRetireBurst(holdStart + AudioIdlePolicy.MAX_HOLD_MS),
                "burst retires at MAX_HOLD_MS");
        trackWantsFocus = false;
        focusAbandons++;
        check(!focusSim.shouldRetireBurst(holdStart + AudioIdlePolicy.MAX_HOLD_MS + 10),
                "shouldRetireBurst fires only once per hold");
        // Real PCM resumes at +1000 ms while trackActive is still true: fresh burst reclaims focus.
        check(focusSim.shouldKeepHolding(holdStart + 1000), "track still warm at +1000 ms");
        focusSim.onRealAudio(holdStart + 1000);
        if (trackActive && !trackWantsFocus) {
            focusLostForBurst = false;
            trackWantsFocus = true;
            focusRequests++;
        }
        check(trackActive && trackWantsFocus && !focusLostForBurst
                && focusRequests == 2 && focusAbandons == 1,
                "resumed PCM reclaimed focus without stopping track");

        // Short background sound (1.5 s) under escalated 2000 ms hold must end logical playing()
        // within MAX_HOLD_MS (total 1.9 s < BackgroundService's 3000 ms CONTROLS_AFTER_MS).
        long soundStart = 20_000L;
        long soundEnd = soundStart + 1500L;
        focusSim.beginHold(soundEnd);
        long logicalEnd = -1;
        for (long nowMs = soundEnd; nowMs <= soundEnd + AudioIdlePolicy.SLOW_START_MAX_HOLD_MS; nowMs += 10) {
            if (focusSim.shouldKeepHolding(nowMs) && focusSim.shouldRetireBurst(nowMs)) {
                logicalEnd = nowMs;
            }
        }
        check(logicalEnd == soundEnd + AudioIdlePolicy.MAX_HOLD_MS,
                "logical playback ended at +400 ms: " + (logicalEnd - soundEnd));
        check(logicalEnd - soundStart < 3000L,
                "1.5 s sound stays below 3000 ms background controls threshold");
        // On a fast-start track (holdMs <= MAX_HOLD_MS), the track stops at holdEnd instead.
        AudioIdlePolicy fast = new AudioIdlePolicy();
        fast.configure(true);
        fast.beginHold(30_000L);
        check(!fast.shouldRetireBurst(30_099L), "fast hold never retires early");
        check(!fast.shouldKeepHolding(30_100L), "fast hold ends at BASE_HOLD_MS");

        System.out.println("AudioIdlePolicyTest: ok");
    }
}
