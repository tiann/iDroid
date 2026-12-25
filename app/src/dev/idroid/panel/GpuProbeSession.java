// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.HashMap;
import java.util.Map;

/**
 * Owns the setup guide's GPU probes.
 *
 * <p>Each probe has an identity and exactly one terminal event: a result, an exception mapped
 * to the failure outcome, or a timeout. Results are cached per device so leaving the GPU page
 * does not discard a valid answer, and requesting the same device again while its probe is
 * running reuses that probe instead of starting a duplicate. Superseded, cancelled, timed-out
 * and late callbacks are ignored and cannot overwrite newer state.
 *
 * <p>All state-changing calls and listener callbacks run on the scheduler's thread (the main
 * thread in the app). The probe itself runs on the injected executor.
 */
final class GpuProbeSession<D, R> {
    interface Probe<D, R> {
        R run(D device) throws Exception;
    }

    interface Executor {
        Task execute(Runnable work);
    }

    interface Task {
        void cancel();
    }

    interface Scheduler {
        void post(Runnable action);

        Cancelable postDelayed(Runnable action, long delayMs);
    }

    interface Cancelable {
        void cancel();
    }

    interface Listener<D, R> {
        void onProbeFinished(D device, R result, boolean timedOut);
    }

    private final Probe<D, R> probe;
    private final R failure;
    private final long timeoutMs;
    private final Executor executor;
    private final Scheduler scheduler;
    private final Listener<D, R> listener;
    private final Map<D, R> results = new HashMap<>();
    private long nextId = 1;
    private boolean closed;
    private Active<D> active;

    private static final class Active<D> {
        final long id;
        final D device;
        Task task;
        Cancelable timeout;

        Active(long id, D device) {
            this.id = id;
            this.device = device;
        }
    }

    GpuProbeSession(Probe<D, R> probe, R failure, long timeoutMs,
                    Executor executor, Scheduler scheduler, Listener<D, R> listener) {
        if (probe == null || failure == null || executor == null || scheduler == null || listener == null)
            throw new NullPointerException();
        if (timeoutMs <= 0) throw new IllegalArgumentException("timeoutMs must be positive");
        this.probe = probe;
        this.failure = failure;
        this.timeoutMs = timeoutMs;
        this.executor = executor;
        this.scheduler = scheduler;
        this.listener = listener;
    }

    /** The cached result for `device`, or null when it has not answered yet. */
    R result(D device) {
        return results.get(device);
    }

    boolean isProbing(D device) {
        return active != null && active.device.equals(device);
    }

    /**
     * Ensures `device` has a cached result or an active probe. Reuses an active probe for the
     * same device; a request for another device supersedes the old probe.
     */
    R ensure(D device) {
        if (closed) return null;
        if (results.containsKey(device)) {
            if (active != null && !active.device.equals(device)) cancelActive();
            return results.get(device);
        }
        if (active != null && active.device.equals(device)) return null;
        if (active != null) cancelActive();
        start(device);
        return null;
    }

    /**
     * Drops the cached result for `device` and starts a fresh probe, unless a probe for that
     * device is already running (repeated Retry taps then share the running probe).
     */
    void retry(D device) {
        if (closed) return;
        if (active != null && active.device.equals(device)) return;
        if (active != null) cancelActive();
        results.remove(device);
        start(device);
    }

    /**
     * Drops a cached or in-flight result for `device` after a policy change, so the next
     * ensure asks again and any late callback from the superseded probe is ignored.
     */
    void invalidate(D device) {
        if (closed) return;
        results.remove(device);
        if (active != null && active.device.equals(device)) cancelActive();
    }

    /**
     * Drops every cached or in-flight verdict after a global policy change (such as CPU
     * rendering consent), so each device is checked against the new policy on its next visit.
     */
    void invalidateAll() {
        if (closed) return;
        results.clear();
        if (active != null) cancelActive();
    }

    /** Cancels any active probe and makes all later callbacks inert. */
    void close() {
        if (closed) return;
        closed = true;
        cancelActive();
        results.clear();
    }

    private void start(D device) {
        final long id = nextId++;
        final Active<D> request = new Active<>(id, device);
        active = request;
        try {
            request.timeout = scheduler.postDelayed(() -> timeout(id), timeoutMs);
        } catch (Throwable t) {
            finish(id, failure, false);
            return;
        }
        try {
            request.task = executor.execute(() -> runProbe(id, device));
        } catch (Throwable t) {
            finish(id, failure, false);
        }
    }

    private void runProbe(long id, D device) {
        R outcome;
        try {
            outcome = probe.run(device);
            if (outcome == null) outcome = failure;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            outcome = failure;
        } catch (Throwable t) {
            outcome = failure;
        }
        final R result = outcome;
        try {
            scheduler.post(() -> finish(id, result, false));
        } catch (Throwable ignored) {
            // The scheduler is shutting down; close()/timeout owns the lifecycle.
        }
    }

    private void timeout(long id) {
        if (closed) return;
        if (active == null || active.id != id) return;
        Active<D> request = active;
        active = null;
        cancelTask(request);
        results.put(request.device, failure);
        listener.onProbeFinished(request.device, failure, true);
    }

    private void finish(long id, R outcome, boolean timedOut) {
        if (closed) return;
        if (active == null || active.id != id) return;
        Active<D> request = active;
        active = null;
        cancelTimeout(request);
        R answer = outcome == null ? failure : outcome;
        results.put(request.device, answer);
        listener.onProbeFinished(request.device, answer, timedOut);
    }

    private void cancelActive() {
        Active<D> request = active;
        if (request == null) return;
        active = null;
        cancelTimeout(request);
        cancelTask(request);
    }

    private static <D> void cancelTimeout(Active<D> request) {
        if (request.timeout == null) return;
        try {
            request.timeout.cancel();
        } catch (RuntimeException ignored) {
            // The identity check already makes the timeout callback inert.
        }
    }

    private static <D> void cancelTask(Active<D> request) {
        if (request.task == null) return;
        try {
            request.task.cancel();
        } catch (RuntimeException ignored) {
            // Cancellation is best effort; the identity check makes the callback inert.
        }
    }
}
