// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.PowerManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * DownloadService against the stand-ins in service-stubs and a main thread the test drives itself.
 *
 * The window that swallows a start is the one between onTimeout and the old worker's finally: the
 * worker is out of its read but has not posted yet. The download here waits where the test says, so
 * that window is held open and a start can be put inside it, which a device only manages by timing.
 */
public final class DownloadServiceTest {
    private static final java.util.List<CountDownLatch> GATES = new java.util.ArrayList<>();

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static void services() {
        Context.put(PowerManager.class, new PowerManager());
        Context.put(WifiManager.class, new WifiManager());
        Context.put(NotificationManager.class, new NotificationManager());
    }

    private static DownloadService fresh() {
        services();
        DownloadService s = new DownloadService();
        s.attachBaseContext(new Context());
        return s;
    }

    private static Intent start() { return new Intent().setAction(DownloadService.START); }

    /** The next download starts and then waits, holding the run open until the test lets it go. */
    private static CountDownLatch hold() {
        CountDownLatch gate = new CountDownLatch(1);
        GATES.add(gate);
        FirmwareDownload.gate = gate;
        FirmwareDownload.entered = new CountDownLatch(1);
        return gate;
    }

    private static void await(CountDownLatch latch, String what) {
        try {
            check(latch.await(10, TimeUnit.SECONDS), "timed out: " + what);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Main thread work: run what the workers post, until nothing more comes. Delayed work (the
     * progress tick) is not due in a test, so it is not part of this.
     */
    private static void quiet() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        long emptySince = 0;
        while (System.nanoTime() < deadline) {
            if (Handler.queued() > 0) {
                Handler.drain();
                emptySince = 0;
            } else if (emptySince == 0) {
                emptySince = System.nanoTime();
            } else if (System.nanoTime() - emptySince > TimeUnit.MILLISECONDS.toNanos(150)) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("the main thread never went quiet");
    }

    public static void main(String[] args) {
        try {
            run();
        } finally {
            // A failure must not leave a download waiting: the worker thread would keep the run alive.
            for (CountDownLatch gate : GATES) gate.countDown();
        }
        System.out.println("DownloadServiceTest: ok");
    }

    private static void run() {
        DownloadService s = fresh();
        CountDownLatch first = hold();
        s.onStartCommand(start(), 0, 1);
        await(FirmwareDownload.entered, "the first download started");
        check(DownloadService.running(), "a start left no run");

        s.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        check(!DownloadService.running(), "onTimeout left the run slot filled: the next start is swallowed by it");
        check(!DownloadService.installing(), "onTimeout left the install slot filled");

        CountDownLatch second = hold();
        s.onStartCommand(start(), 0, 2);
        await(FirmwareDownload.entered, "the second download started");
        check(FirmwareDownload.runs == 2, "the start after onTimeout began no download: " + FirmwareDownload.runs);
        check(DownloadService.running(), "the start after onTimeout left no run");

        first.countDown();  // the first run's worker comes out of its read and posts its finally
        quiet();
        check(DownloadService.running(), "the first run's finally cleared the second run's slot");

        second.countDown();
        quiet();
        check(!DownloadService.running(), "a run's own finally did not clear its slot");
        check(!DownloadService.installing(), "the install slot was left filled");
    }
}
