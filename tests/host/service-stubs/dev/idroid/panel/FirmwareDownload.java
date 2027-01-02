// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;

import java.util.concurrent.CountDownLatch;

/**
 * A download that starts and then waits where the test tells it to, so the service can be caught
 * mid-run: a real read blocks for seconds, and that window is the whole point.
 */
class FirmwareDownload {
    static volatile CountDownLatch gate = new CountDownLatch(0);
    static volatile CountDownLatch entered = new CountDownLatch(0);
    static volatile int runs;
    static volatile int stops;
    static volatile boolean downloaded;

    static final Status status = new Status();

    final boolean anyNetwork;

    FirmwareDownload(Context c, boolean anyNetwork) { this.anyNetwork = anyNetwork; }

    static boolean downloaded(Context c) { return downloaded; }
    static long total(Context c) { return 100; }

    void run() {
        CountDownLatch g = gate;
        runs++;
        entered.countDown();
        try {
            g.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void stop() { stops++; }

    enum Phase { WAITING, DOWNLOADING, DONE }

    static final class Status {
        static final Status ONE = new Status();
        static Status get() { return ONE; }
        Phase phase = Phase.WAITING;
        long done;
        double speed;
        boolean metered;
    }
}
