// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Android keeps the power key. Both volume buttons together take an iOS screenshot. */
abstract class VolumeKeys implements Runnable {
    static final int CHORD_MS = 150;
    static final int TRIPLE_MS = 450;
    // HID Usage Tables, Consumer page.
    static final int POWER = 0x30, VOLUME_UP = 0xE9, VOLUME_DOWN = 0xEA;

    /** Non-negative ms schedules run(); negative ms cancels a scheduled run(). */
    abstract void delay(long ms);
    abstract void key(int usage, boolean down);
    // One outbox entry. Negative usages release the key.
    abstract void chord(int... changes);
    long now() { return System.nanoTime() / 1_000_000L; }

    private enum State { IDLE, PENDING, VOLUME, SCREENSHOT, DRAIN }
    private State state = State.IDLE;
    private boolean upHeld, downHeld;
    private boolean tapUp;
    private long firstTapAt;
    private int tapCount;

    void handle(boolean up, boolean down, boolean canceled, boolean defer) {
        if ((up ? upHeld : downHeld) == down) return;
        if (up) upHeld = down; else downHeld = down;
        if (state == State.DRAIN) {
            if (!upHeld && !downHeld) state = State.IDLE;
            return;
        }
        if (state == State.PENDING || (state == State.IDLE && tapCount > 0)) delay(-1);
        if (!down) {
            long nextDelay = -1;
            if (state == State.PENDING) {
                if (!canceled) {
                    if (defer) {
                        nextDelay = handleTap(up);
                    } else {
                        int usage = up ? VOLUME_UP : VOLUME_DOWN;
                        chord(usage, -usage);
                    }
                } else {
                    flushTaps();
                }
            } else {
                release(up);
            }
            state = upHeld || downHeld ? State.DRAIN : State.IDLE;
            if (nextDelay >= 0 && state == State.IDLE) delay(nextDelay);
        } else if (upHeld && downHeld) {
            flushTaps();
            // A late second button can arrive after volume has started. Never leave
            // volume down held with power: iOS would show its emergency slider.
            if (state == State.VOLUME && !up) {
                key(POWER, true);  // volume up is already down
            } else if (state == State.VOLUME) {
                // Switch to volume up before pressing power, as in the up-first case.
                // Keep the writer from draining the release on its own (#4656).
                chord(-VOLUME_DOWN, VOLUME_UP, POWER);
            } else {
                chord(POWER, VOLUME_UP);
            }
            state = State.SCREENSHOT;
        } else {
            if (defer && tapCount > 0 && (tapUp != up || (now() - firstTapAt) > TRIPLE_MS)) {
                flushTaps();
            }
            // A lone volume press would put the volume indicator in the screenshot (#2481).
            state = State.PENDING;
            if (defer) delay(CHORD_MS); else run();
        }
    }

    private long handleTap(boolean up) {
        long t = now();
        if (tapCount > 0 && (tapUp != up || (t - firstTapAt) > TRIPLE_MS)) {
            flushTaps();
        }
        if (tapCount == 0) {
            tapUp = up;
            firstTapAt = t;
        }
        tapCount++;
        if (tapCount == 3) {
            tapCount = 0;
            chord(POWER, -POWER, POWER, -POWER, POWER, -POWER);
            return -1;
        }
        long remaining = (firstTapAt + TRIPLE_MS) - t;
        return remaining > 0 ? remaining : 0;
    }

    private void flushTaps() {
        if (tapCount == 0) return;
        int usage = tapUp ? VOLUME_UP : VOLUME_DOWN;
        int[] changes = new int[tapCount * 2];
        for (int i = 0; i < tapCount; i++) {
            changes[i * 2] = usage;
            changes[i * 2 + 1] = -usage;
        }
        tapCount = 0;
        chord(changes);
    }

    @Override public void run() {
        if (state == State.IDLE) {
            flushTaps();
            return;
        }
        if (state != State.PENDING) return;
        flushTaps();
        state = State.VOLUME;
        key(upHeld ? VOLUME_UP : VOLUME_DOWN, true);
    }

    private void release(boolean up) {
        if (state == State.SCREENSHOT) chord(-VOLUME_UP, -POWER);
        if (state == State.VOLUME) key(up ? VOLUME_UP : VOLUME_DOWN, false);
    }

    void cancel() {
        if (state == State.PENDING || (state == State.IDLE && tapCount > 0)) delay(-1);
        release(upHeld);
        upHeld = downHeld = false;
        flushTaps();
        state = State.IDLE;
    }
}
