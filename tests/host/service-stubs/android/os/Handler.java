// SPDX-License-Identifier: GPL-3.0-or-later

package android.os;

import java.util.ArrayList;
import java.util.List;

/**
 * A main thread the test drives itself: posted work queues up and runs when the test calls drain,
 * so the order the service sees is the order Android would give it.
 */
public class Handler {
    private static final List<Runnable> QUEUE = new ArrayList<>();

    public Handler(Looper looper) {}

    public boolean post(Runnable r) {
        synchronized (QUEUE) { QUEUE.add(r); }
        return true;
    }

    /** Delayed work (the once-a-second progress tick) is not due while the test runs, so it is dropped. */
    public boolean postDelayed(Runnable r, long delayMillis) { return true; }

    public void removeCallbacks(Runnable r) {
        synchronized (QUEUE) { QUEUE.remove(r); }
    }

    /** Runs everything queued now, once each; work reposted while draining waits for the next call. */
    public static void drain() {
        List<Runnable> batch;
        synchronized (QUEUE) {
            batch = new ArrayList<>(QUEUE);
            QUEUE.clear();
        }
        for (Runnable r : batch) r.run();
    }

    public static int queued() {
        synchronized (QUEUE) { return QUEUE.size(); }
    }
}
