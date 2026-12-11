// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Only the power worker changes the guest; the UI observes its requested power state. */
final class GuestPower {
    static final String KEY = "guest-power";
    static final int ON = 0, STOPPING = 1, OFF = 2, STOP_FAILED = 3;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static boolean stopping;  // main thread

    static int state(Context c) { return PanelSettings.prefs(c).getInt(KEY, ON); }

    interface BootListener { void finished(Kernel.State state, boolean first); }
    static void boot(Context c, BootListener listener) {
        worker.execute(() -> {
            if (state(c) != ON) return;
            boolean first = Setup.firstBoot(c);
            Kernel.State result = Kernel.boot(c);
            main.post(() -> listener.finished(result, first));
        });
    }

    // Persist the request before stopping: even if Android kills the Activity or app
    // during shutdown, reopening it finishes that request instead of booting the guest.
    static void stop(Context c) {
        if (stopping) return;
        stopping = true;
        SharedPreferences prefs = PanelSettings.prefs(c);
        prefs.edit().putInt(KEY, STOPPING).apply();
        worker.execute(() -> {
            boolean stopped = Kernel.shutdown(c);
            main.post(() -> {
                stopping = false;
                prefs.edit().putInt(KEY, stopped ? OFF : STOP_FAILED).apply();
            });
        });
    }

    static void start(Context c) {
        if (state(c) == OFF) PanelSettings.prefs(c).edit().putInt(KEY, ON).apply();
    }

    private GuestPower() { }
}
