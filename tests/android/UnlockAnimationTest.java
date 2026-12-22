// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

public class UnlockAnimationTest {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static void near(float got, float want, String what) {
        if (Math.abs(got - want) > 0.0001f)
            throw new AssertionError(what + ": " + got + " != " + want);
    }

    private static void timing() {
        long start = 10_000;
        near(UnlockAnimation.progress(start, start - 1), 0f, "before the start");
        near(UnlockAnimation.progress(start, start), 0f, "at the start");
        near(UnlockAnimation.progress(start, start + UnlockAnimation.DURATION_MS / 2), 0.5f,
                "halfway");
        near(UnlockAnimation.progress(start, start + UnlockAnimation.DURATION_MS), 1f,
                "at the end");
        near(UnlockAnimation.progress(start, start + 10 * UnlockAnimation.DURATION_MS), 1f,
                "after the end");

        check(UnlockAnimation.scale(0f) > 1f, "the picture starts enlarged");
        near(UnlockAnimation.scale(1f), 1f, "the picture ends at its own size");
        check(UnlockAnimation.alpha(0f) > 0f && UnlockAnimation.alpha(0f) < 1f,
                "the picture starts nearly whole");
        near(UnlockAnimation.alpha(1f), 1f, "the picture ends whole");
        float lastScale = Float.MAX_VALUE, lastAlpha = -1f;
        for (int i = 0; i <= 20; i++) {
            float p = i / 20f;
            float scale = UnlockAnimation.scale(p), alpha = UnlockAnimation.alpha(p);
            check(scale <= lastScale, "the scale only settles at " + p);
            check(alpha >= lastAlpha, "the opacity only grows at " + p);
            lastScale = scale;
            lastAlpha = alpha;
        }
        near(UnlockAnimation.scale(-1f), UnlockAnimation.scale(0f), "scale clamps below");
        near(UnlockAnimation.alpha(2f), 1f, "alpha clamps above");
    }

    private static void gate() {
        UnlockAnimation.Gate gate = new UnlockAnimation.Gate();
        check(!gate.tryStart(0, true), "nothing armed, nothing starts");

        // Armed on entry, the link still reconnecting: it waits, then starts once ready.
        gate.arm(1000);
        check(!gate.tryStart(1100, false), "not ready yet");
        check(gate.armed(), "still armed while it waits");
        gate.arm(1200);  // the same entry said again does not extend the wait
        check(gate.tryStart(2000, true), "starts when the picture is ready");
        check(!gate.armed(), "spent once started");
        check(!gate.tryStart(2100, true), "and does not start twice");

        // Android's user-present broadcast for the same unlock arms it again at once.
        gate.arm(2200);
        check(!gate.tryStart(2200, true), "the duplicate unlock is not a second transition");
        check(!gate.armed(), "the duplicate is spent, not queued");

        // A later entry is its own transition.
        gate.arm(2000 + UnlockAnimation.REPEAT_GUARD_MS);
        check(gate.tryStart(2000 + UnlockAnimation.REPEAT_GUARD_MS, true),
                "a later entry plays again");

        // An arm that waited through a boot is dropped, however ready the picture then is.
        UnlockAnimation.Gate booting = new UnlockAnimation.Gate();
        booting.arm(0);
        check(!booting.tryStart(UnlockAnimation.ARM_TIMEOUT_MS + 1, true),
                "a stale arm does not play after the boot");
        check(!booting.armed(), "a stale arm is dropped");
        booting.arm(UnlockAnimation.ARM_TIMEOUT_MS + 2);
        check(booting.tryStart(UnlockAnimation.ARM_TIMEOUT_MS + 2, true),
                "the next entry arms afresh");

        // The edge of the wait itself still counts.
        UnlockAnimation.Gate edge = new UnlockAnimation.Gate();
        edge.arm(5000);
        check(edge.tryStart(5000 + UnlockAnimation.ARM_TIMEOUT_MS, true),
                "ready at the last moment still plays");

        UnlockAnimation.Gate cancelled = new UnlockAnimation.Gate();
        cancelled.arm(0);
        cancelled.cancel();
        check(!cancelled.tryStart(100, true), "a cancelled arm does not play");
    }

    private static void lockScreen() {
        long retry = UnlockAnimation.SIDE_BUTTON_RETRY_MS;

        // Leaving a lit guest presses once; the duplicate description (screen-off and
        // onStop) does not press again while the sleep is still landing, and the dark
        // report confirms with no further press.
        UnlockAnimation.LockGate leaving = new UnlockAnimation.LockGate();
        check(leaving.want(true, true, true, 0), "leaving a lit guest presses to lock");
        check(!leaving.want(true, true, true, 500),
                "the same leaving described again does not press");
        check(!leaving.reconcile(true, true, 1000), "still lit, press settling: no press");
        check(!leaving.reconcile(true, false, 1500), "dark report confirms the lock");
        check(!leaving.reconcile(true, false, 2000), "confirmed: nothing wanted");

        // Returning to a dark guest presses once; resume and user-present together
        // press once between them.
        UnlockAnimation.LockGate returning = new UnlockAnimation.LockGate();
        check(returning.want(false, true, false, 0), "returning to a dark guest presses");
        check(!returning.want(false, true, false, 200),
                "the same returning described again does not press");
        check(!returning.reconcile(true, true, 800), "lit report confirms the wake");

        // Already on the wanted side: no press either way.
        UnlockAnimation.LockGate settled = new UnlockAnimation.LockGate();
        check(!settled.want(true, true, false, 0), "already dark: leaving does not wake it");
        check(!settled.want(false, true, true, 100), "already lit: returning does not lock it");

        // A recreated panel knows nothing yet: no press on the guess, then the first
        // report decides. Dark and wanted awake presses; dark and wanted locked does not.
        UnlockAnimation.LockGate recreated = new UnlockAnimation.LockGate();
        check(!recreated.want(false, false, true, 0), "unknown panel: no press on a guess");
        check(recreated.reconcile(true, false, 300),
                "first report dark, wanted awake: press");
        UnlockAnimation.LockGate recreatedDark = new UnlockAnimation.LockGate();
        check(!recreatedDark.want(true, false, true, 0), "unknown panel: no press on a guess");
        check(!recreatedDark.reconcile(true, false, 300),
                "first report dark, wanted locked: no press");

        // Quick leave-and-return before iOS finishes sleeping: the return wants awake,
        // the panel still reports lit, so no press yet; when the sleep lands dark, the
        // report presses to wake. The mirror image holds too.
        UnlockAnimation.LockGate quick = new UnlockAnimation.LockGate();
        check(quick.want(true, true, true, 0), "leave presses to lock");
        check(!quick.want(false, true, true, 400),
                "return before the sleep lands: still lit, no press");
        check(quick.reconcile(true, false, 900), "sleep lands dark, wanted awake: press");
        check(!quick.reconcile(true, true, 1400), "wake lands lit: confirmed");
        UnlockAnimation.LockGate quickBack = new UnlockAnimation.LockGate();
        check(quickBack.want(false, true, false, 0), "return presses to wake");
        check(!quickBack.want(true, true, false, 400),
                "leave before the wake lands: still dark, no press");
        check(quickBack.reconcile(true, true, 900), "wake lands lit, wanted locked: press");

        // The sleep report can take longer than the retry wait: the timer's look at
        // the stale lit state must not discard the wake, and the eventual dark report
        // still presses. The mirror image holds too.
        UnlockAnimation.LockGate lateSleep = new UnlockAnimation.LockGate();
        check(lateSleep.want(true, true, true, 0), "leave presses to lock");
        check(!lateSleep.want(false, true, true, 400), "return before the sleep lands");
        check(!lateSleep.reconcile(true, true, retry + 100, false),
                "retry timer sees stale lit: wake kept, no press");
        check(lateSleep.pending() && lateSleep.wantsAwake(), "wake still pending");
        check(lateSleep.reconcile(true, false, retry + 2000),
                "late sleep report dark, wanted awake: press");
        UnlockAnimation.LockGate lateWake = new UnlockAnimation.LockGate();
        check(lateWake.want(false, true, false, 0), "return presses to wake");
        check(!lateWake.want(true, true, false, 400), "leave before the wake lands");
        check(!lateWake.reconcile(true, false, retry + 100, false),
                "retry timer sees stale dark: lock kept, no press");
        check(lateWake.reconcile(true, true, retry + 2000),
                "late wake report lit, wanted locked: press");

        // A press iOS did not take may press again once it should have landed, and
        // cancelling (setting off) drops the want entirely.
        UnlockAnimation.LockGate ignored = new UnlockAnimation.LockGate();
        check(ignored.want(true, true, true, 0), "leave presses to lock");
        check(!ignored.reconcile(true, true, retry - 1), "too soon to call it ignored");
        check(ignored.reconcile(true, true, retry), "still lit after the retry wait: press");
        ignored.cancel();
        check(!ignored.reconcile(true, true, retry + 5000), "cancelled: no press");

        // A want recorded while the panel reconnects survives until its first report,
        // but not forever: a stale want must not press over later use.
        UnlockAnimation.LockGate reconnecting = new UnlockAnimation.LockGate();
        check(!reconnecting.want(false, false, true, 0), "reconnecting: want recorded");
        check(reconnecting.reconcile(true, false, 5000),
                "first report after reconnect, dark and wanted awake: press");
        UnlockAnimation.LockGate stale = new UnlockAnimation.LockGate();
        check(!stale.want(false, false, true, 0), "reconnecting: want recorded");
        check(!stale.reconcile(true, false, UnlockAnimation.LOCK_WANT_TIMEOUT_MS + 1),
                "stale want: no press");
        check(!stale.pending(), "stale want: no longer pending");

        // Pending/wantsAwake drive the link staying up and tap suppression.
        UnlockAnimation.LockGate wake = new UnlockAnimation.LockGate();
        check(!wake.pending() && !wake.wantsAwake(), "no want: not pending");
        check(wake.want(false, true, false, 0), "wake: press");
        check(wake.pending() && wake.wantsAwake(), "wake in flight: pending, wants awake");
        check(!wake.reconcile(true, true, 100), "wake lands: no press");
        check(!wake.pending() && !wake.wantsAwake(), "wake landed: settled");
        UnlockAnimation.LockGate lock = new UnlockAnimation.LockGate();
        check(lock.want(true, true, true, 0), "lock: press");
        check(lock.pending() && !lock.wantsAwake() && lock.wantsLocked(),
                "lock in flight: pending, wants locked");

        // Dark reconnect, wake confirmed lit under the splash, then departure before
        // the splash fades with no further power report: the known lit state presses
        // the lock at once instead of stranding it on a report that never comes.
        UnlockAnimation.LockGate splashLeave = new UnlockAnimation.LockGate();
        check(!splashLeave.want(false, false, true, 0), "reconnect: wake recorded");
        check(splashLeave.reconcile(true, false, 400), "dark report: wake press");
        check(!splashLeave.reconcile(true, true, 900), "lit report confirms the wake");
        check(splashLeave.want(true, true, true, 1000),
                "leave before splash fades, known lit: lock press, no report needed");

        // Leaving during a disconnect under the splash records the lock against an
        // unknown panel (no press consumed by the dead link); the lit reconnect
        // report then presses.
        UnlockAnimation.LockGate disconnected = new UnlockAnimation.LockGate();
        check(!disconnected.want(true, false, true, 0),
                "disconnected under splash: lock recorded, no press");
        check(disconnected.pending() && disconnected.wantsLocked(),
                "disconnected: lock still pending");
        check(disconnected.reconcile(true, true, 1500),
                "lit reconnect report: lock press");

        // The link kept up for a settling lock retires only once no want is pending
        // or the whole reconciliation window has passed, so the late wake report
        // above (5000 ms, past the old fixed deadline) still reaches the gate.
        check(!UnlockAnimation.lockLinkMayRetire(true, 4400),
                "pending want: link stays up past the old deadline");
        check(!UnlockAnimation.lockLinkMayRetire(true,
                UnlockAnimation.LOCK_WANT_TIMEOUT_MS), "pending want: link stays up");
        check(UnlockAnimation.lockLinkMayRetire(true,
                UnlockAnimation.LOCK_WANT_TIMEOUT_MS
                        + UnlockAnimation.SIDE_BUTTON_RETRY_MS + 1),
                "window passed: link may retire");
        check(UnlockAnimation.lockLinkMayRetire(false, 0), "nothing pending: retire");
    }

    public static void main(String[] args) {
        timing();
        gate();
        lockScreen();
    }
}
