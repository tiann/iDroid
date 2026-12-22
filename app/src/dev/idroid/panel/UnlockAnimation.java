// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * The optional transition when the iPhone panel comes back in front of the user: the guest
 * picture starts a little enlarged and settles into place, as the Home Screen does when a
 * cover sheet is dismissed. It is drawn by the Android panel over the picture it already
 * has; the guest is not locked or unlocked. The alternative below it in Settings locks
 * iOS for real instead, so returning wakes its own Lock Screen.
 *
 * This class is the timing alone, so it can be tested without Android: when an armed
 * transition may start, and how far it has got. PanelView owns the picture.
 */
final class UnlockAnimation {
    /** Panel preferences: play the transition on entry and on Android unlock. Off by default. */
    static final String PREF = "unlock_animation";

    /**
     * Panel preferences: lock iOS itself when the user leaves, and wake it to its own
     * Lock Screen when they come back. Off by default; takes the place of the transition
     * above while it is on, since dismissing the Cover Sheet is the animation.
     */
    static final String LOCK_PREF = "lock_screen";

    /** A side-button press the panel itself makes, long enough for iOS to take it as one. */
    static final long SIDE_BUTTON_MS = 150;
    /**
     * How long a press may take to show in the panel's power state before the same
     * direction may press again. iOS sleeps and wakes in well under this; a press that
     * has not landed by then was not taken, not merely slow.
     */
    static final long SIDE_BUTTON_RETRY_MS = 3000;
    /**
     * How long a wanted state may wait for the panel to report (a reconnect, a slow
     * sleep) before it is stale: a want from minutes ago must not press the button
     * over whatever the user has done since.
     */
    static final long LOCK_WANT_TIMEOUT_MS = 30_000;

    /**
     * The Lock Screen setting's state: which side of the lock iOS should be on, against
     * what the panel last reported. The side button only toggles, and the report lags
     * the press (and a recreated panel has no report at all), so a leaving or returning
     * records the wanted end state and presses are reconciled against reports as they
     * land, rather than decided once from a possibly stale panel state. A quick
     * leave-and-return, a duplicate broadcast, and a slow guest sleep all settle on the
     * last wanted state with at most one press per direction change. Pure, so the races
     * are unit-tested; PanelView owns the button and the reports. Main thread.
     */
    static final class LockGate {
        private Boolean wanted;  // TRUE: locked (dark), FALSE: awake (lit), null: no want
        private Boolean inFlight;  // direction of a press not yet confirmed by a report
        private long pressedAt;
        private long wantedAt;

        /** The user is leaving (lock) or back (wake). True: press the side button now. */
        boolean want(boolean lock, boolean panelKnown, boolean panelOn, long now) {
            wanted = lock;
            wantedAt = now;
            // The state read here may predate a press still landing, so it is not a
            // fresh report: it must not settle the want (see reconcile).
            return reconcile(panelKnown, panelOn, now, false);
        }

        /**
         * A panel power report landed. True: press the side button now, because the
         * guest is on the wrong side of the wanted state and no press toward it is
         * still settling. A report matching the want does not settle it while a press
         * the other way is still in flight: that press is about to move the panel,
         * and the report after it is the one that decides.
         */
        boolean reconcile(boolean panelKnown, boolean panelOn, long now) {
            return reconcile(panelKnown, panelOn, now, true);
        }

        /**
         * As reconcile, with freshReport false for the retry timer (and want): the
         * panel state it reads is the last report, which may predate a press the
         * other way that is still landing, however long iOS takes over it. Such a
         * look must not settle a want that state happens to match; only a report
         * landing after the press, or the want timeout, resolves it. A same-direction
         * press that brought no report may still press again.
         */
        boolean reconcile(boolean panelKnown, boolean panelOn, long now, boolean freshReport) {
            if (wanted == null) return false;
            if (now - wantedAt > LOCK_WANT_TIMEOUT_MS) {
                cancel();
                return false;
            }
            if (!panelKnown) return false;
            boolean settling = inFlight != null && now - pressedAt < SIDE_BUTTON_RETRY_MS;
            if (panelOn != wanted) {  // locked is dark, awake is lit: already there
                if (inFlight != null && inFlight != wanted && (settling || !freshReport))
                    return false;  // a press the other way may yet move it: wait for its report
                wanted = null;
                inFlight = null;
                return false;
            }
            if (settling && inFlight == wanted) return false;
            inFlight = wanted;
            pressedAt = now;
            return true;
        }

        /** A want is still waiting for its report (or its press to land). */
        boolean pending() {
            return wanted != null;
        }

        /** The wanted state is awake: an automatic wake is already on its way. */
        boolean wantsAwake() {
            return wanted != null && !wanted;
        }

        /** The wanted state is locked: an automatic lock is already on its way. */
        boolean wantsLocked() {
            return wanted != null && wanted;
        }

        /** No want after all: the setting went off, or the guest is booting or failed. */
        void cancel() {
            wanted = null;
            inFlight = null;
        }
    }

    /**
     * Whether a panel link kept up only for a settling lock may retire: not while a
     * want is pending inside its reconciliation window, or a report landing after
     * the old fixed deadline (a wake slower than the retry wait) would reach a dead
     * link and strand iOS awake behind the user. The want timeout bounds the wait.
     */
    static boolean lockLinkMayRetire(boolean pending, long retiringForMs) {
        return !pending || retiringForMs > LOCK_WANT_TIMEOUT_MS + SIDE_BUTTON_RETRY_MS;
    }

    static final long DURATION_MS = 450;
    /**
     * How long an entry may wait for the panel link to reconnect to a running guest. A
     * fresh boot takes far longer and has its own boot animation, so an arm that is still
     * waiting after this is dropped rather than played over the Home Screen minutes later.
     */
    static final long ARM_TIMEOUT_MS = 2500;
    /**
     * Entry and Android's user-present broadcast describe the same unlock and can both
     * arrive; a second start this soon after the first is that duplicate, not a new entry.
     */
    static final long REPEAT_GUARD_MS = 1000;

    private static final float START_SCALE = 1.08f;
    private static final float START_ALPHA = 0.88f;

    private UnlockAnimation() {}

    /** How far through the transition `now` is, from 0 to 1. */
    static float progress(long start, long now) {
        if (now <= start) return 0f;
        return Math.min(1f, (now - start) / (float) DURATION_MS);
    }

    /** The picture's scale at `progress`: enlarged at first, exactly its own size at the end. */
    static float scale(float progress) {
        return 1f + (START_SCALE - 1f) * (1f - easeOut(progress));
    }

    /** The picture's opacity at `progress`: nearly whole at first, whole at the end. */
    static float alpha(float progress) {
        return START_ALPHA + (1f - START_ALPHA) * easeOut(progress);
    }

    private static float easeOut(float progress) {
        float p = Math.max(0f, Math.min(1f, progress));
        float left = 1f - p;
        return 1f - left * left * left;
    }

    /**
     * One armed transition. Arming is cheap and may happen before the guest picture is
     * ready to show (the link is still reconnecting); starting waits for readiness, but
     * only for ARM_TIMEOUT_MS, and only once per entry.
     */
    static final class Gate {
        private long armedAt = -1;
        private long lastStart = -1;

        void arm(long now) {
            if (armedAt < 0) armedAt = now;
        }

        void cancel() {
            armedAt = -1;
        }

        boolean armed() {
            return armedAt >= 0;
        }

        /** Drops an arm that waited too long. True where there is still one waiting. */
        boolean expire(long now) {
            if (armedAt >= 0 && now - armedAt > ARM_TIMEOUT_MS) armedAt = -1;
            return armedAt >= 0;
        }

        /**
         * Starts the transition where one is armed and the picture is ready. An arm that
         * is not ready yet stays armed; one that starts, times out, or duplicates a start
         * inside the repeat guard is spent.
         */
        boolean tryStart(long now, boolean ready) {
            if (!expire(now) || !ready) return false;
            armedAt = -1;
            if (lastStart >= 0 && now - lastStart < REPEAT_GUARD_MS) return false;
            lastStart = now;
            return true;
        }
    }
}
