// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.concurrent.TimeUnit;

/**
 * Waiting for a thread that may never finish. A thread stuck in a blocking write to a peer that
 * stopped reading cannot be interrupted, so a session that waits for it without a limit waits
 * for ever, and everything it holds (an encoder, a codec) is never given back.
 *
 * <p>Kept free of Android imports so a host JVM test runs it (tests/android/ThreadWaitTest.java).
 */
final class ThreadWait {
    private ThreadWait() { }

    /** Waits for the thread at most ms, and never for ever: false when it is still running. */
    static boolean join(Thread thread, long ms) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, ms));
        boolean interrupted = false;
        try {
            while (true) {
                long left = deadline - System.nanoTime();
                if (left <= 0) return !thread.isAlive();
                try {
                    thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
                } catch (InterruptedException e) {
                    interrupted = true;
                }
                if (!thread.isAlive()) return true;
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
