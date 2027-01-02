// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.concurrent.atomic.AtomicBoolean;

/** Standalone unit test for {@link ThreadWait}. Run directly with {@code javac} and {@code java}. */
public final class ThreadWaitTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // A writer that finished: joined, and reported joined.
        Thread done = new Thread(() -> { });
        done.start();
        check(ThreadWait.join(done, 2000), "a finished thread is joined");

        // A writer stuck in a blocking write ignores interrupts, as a write to a peer that stopped
        // reading does. The wait must end anyway, and say the writer is still running.
        AtomicBoolean released = new AtomicBoolean();
        Thread stuck = new Thread(() -> {
            while (!released.get()) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ignored) {
                    // A blocking write is not interrupted either.
                }
            }
        }, "stuck-writer");
        stuck.setDaemon(true);
        stuck.start();
        Thread.sleep(50);

        AtomicBoolean finished = new AtomicBoolean();
        AtomicBoolean joined = new AtomicBoolean();
        Thread caller = new Thread(() -> {
            joined.set(ThreadWait.join(stuck, 300));
            finished.set(true);
        }, "session");
        caller.setDaemon(true);
        caller.start();
        caller.join(5000);  // the watchdog: the old wait, without a limit, never returns
        check(finished.get(), "the wait ended even though the writer never did");
        check(!joined.get(), "a writer still running is not reported joined");

        // Shutting the stream down is what unblocks the writer: the wait then returns at once.
        released.set(true);
        check(ThreadWait.join(stuck, 2000), "the writer is joined once it is let go");

        // A wait that is interrupted keeps the caller's interrupt status.
        AtomicBoolean interruptedKept = new AtomicBoolean();
        Thread stuckAgain = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ignored) {
                }
            }
        }, "stuck-again");
        stuckAgain.setDaemon(true);
        stuckAgain.start();
        Thread interrupter = new Thread(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
            }
            Thread.currentThread().interrupt();
            ThreadWait.join(stuckAgain, 200);
            interruptedKept.set(Thread.currentThread().isInterrupted());
        }, "interrupted-waiter");
        interrupter.setDaemon(true);
        interrupter.start();
        interrupter.join(5000);
        check(interruptedKept.get(), "the caller's interrupt status is kept");

        System.out.println("ThreadWaitTest passed: a wait always ends, says whether the thread did, and keeps the interrupt");
    }
}
