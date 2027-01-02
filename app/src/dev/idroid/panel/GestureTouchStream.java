// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.view.MotionEvent;

import java.util.ArrayDeque;
import java.util.function.Consumer;

/** Merges window and monitor copies, including ROM redirects that cancel only one copy. */
final class GestureTouchStream {
    private static final int WINDOW = 0, MONITOR = 1;
    private static final int UNKNOWN = 0, ACTIVE = 1, CANCELED = 2;
    private static final int MAX_GESTURES = 16, MAX_SAMPLES = 256;
    private final Consumer<MotionEvent> touch;
    private final ArrayDeque<Gesture> gestures = new ArrayDeque<>();
    private long newestDownTime = -1;
    private int newestDeviceId, queuedSamples, revision;
    private boolean draining;
    private MotionEvent delivered;

    GestureTouchStream(Consumer<MotionEvent> touch) { this.touch = touch; }

    void window(MotionEvent event) { window(event, true); }

    /** The DOWN's owner knows whether a root copy can exist for this gesture. */
    void window(MotionEvent event, boolean monitorExpected) {
        MotionEvent display = MotionEvent.obtain(event);
        display.offsetLocation(event.getRawX() - event.getX(), event.getRawY() - event.getY());
        try { accept(WINDOW, display, monitorExpected); }
        finally { display.recycle(); }
    }

    void monitor(MotionEvent event) { accept(MONITOR, event, true); }

    /** A declined or missing root claim cannot later supply a surviving copy. */
    void monitorUnavailable(int deviceId, long downTime) {
        Gesture gesture = find(downTime, deviceId);
        if (gesture == null) return;
        gesture.cancelSource(MONITOR);
        if (queuedSamples > MAX_SAMPLES) cancel();
        else drain();
    }

    private Gesture find(long downTime, int deviceId) {
        for (Gesture pending : gestures)
            if (pending.downTime == downTime && pending.deviceId == deviceId) return pending;
        return null;
    }

    private void accept(int source, MotionEvent event, boolean monitorExpected) {
        int action = event.getActionMasked();
        long began = event.getDownTime();
        Gesture gesture = find(began, event.getDeviceId());
        if (action == MotionEvent.ACTION_DOWN) {
            // The root pipe can trail several complete window gestures. Its old DOWN must
            // neither replay a completed gesture nor cancel the next finger already on glass.
            if (gesture == null) {
                if (began < newestDownTime
                        || (began == newestDownTime && event.getDeviceId() == newestDeviceId)) return;
                if (gestures.size() >= MAX_GESTURES) {
                    int expected = revision + 1;
                    cancel();
                    if (revision != expected || began < newestDownTime
                            || (began == newestDownTime && event.getDeviceId() == newestDeviceId)) return;
                }
                gesture = new Gesture(began, event.getDeviceId());
                gestures.addLast(gesture);
                newestDownTime = began;
                newestDeviceId = event.getDeviceId();
            }
            // Each channel is FIFO. Its next DOWN proves that channel cannot finish an older
            // gesture, but says nothing about an older copy still in the other channel.
            for (Gesture pending : gestures) {
                if (pending == gesture) break;
                pending.cancelSource(source);
            }
            if (source == WINDOW && gesture.state[WINDOW] == UNKNOWN && !monitorExpected)
                gesture.cancelSource(MONITOR);
        }
        if (gesture == null) return;
        gesture.accept(source, event);
        // Bound retained gestures and pointer transitions while a channel is stalled. MOVE
        // samples coalesce below; overflow explicitly releases the guest instead of leaking it.
        if (queuedSamples > MAX_SAMPLES) cancel();
        else drain();
    }

    private void drain() {
        if (draining) return;
        draining = true;
        try {
            while (!gestures.isEmpty()) {
                Gesture gesture = gestures.peekFirst();
                int mine = revision;
                while (!gesture.samples.isEmpty()) {
                    MotionEvent sample = gesture.samples.removeFirst();
                    queuedSamples--;
                    if (delivered != null) delivered.recycle();
                    int action = sample.getActionMasked();
                    delivered = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                            ? null : MotionEvent.obtain(sample);
                    try { touch.accept(sample); }
                    finally { sample.recycle(); }
                    if (revision != mine) break;
                }
                if (revision != mine) continue;  // a callback may have replaced the whole queue
                if (!gesture.finished) return;
                gestures.removeFirst();
                gesture.recycle();
            }
        } finally {
            draining = false;
        }
    }

    private final class Gesture {
        final long downTime;
        final int deviceId;
        final int[] state = new int[2], step = new int[2];
        final ArrayDeque<MotionEvent> samples = new ArrayDeque<>();
        long eventTime;
        int mergedStep;
        boolean finished;
        MotionEvent last;

        Gesture(long downTime, int deviceId) {
            this.downTime = eventTime = downTime;
            this.deviceId = deviceId;
        }

        void accept(int source, MotionEvent event) {
            if (finished) return;
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (state[source] != UNKNOWN) return;
                state[source] = ACTIVE;
                if (last == null) append(event, 0);
                return;
            }
            if (state[source] != ACTIVE) return;
            if (action == MotionEvent.ACTION_CANCEL) {
                cancelSource(source);
                return;
            }
            if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP
                    || action == MotionEvent.ACTION_UP) step[source]++;
            else if (action != MotionEvent.ACTION_MOVE) return;
            int next = step[source];
            // Pointer transitions can share a timestamp. Resampling can also predict a MOVE
            // past the following physical transition, so only MOVE copies use the time watermark.
            if (next < mergedStep || (next == mergedStep
                    && (action != MotionEvent.ACTION_MOVE || event.getEventTime() <= eventTime))) return;
            if (next > mergedStep + 1) return;
            append(event, next);
        }

        void cancelSource(int source) {
            if (finished) return;
            state[source] = CANCELED;
            if (state[1 - source] != CANCELED) return;
            if (last != null) {
                last.setAction(MotionEvent.ACTION_CANCEL);
                append(last, mergedStep);
            }
            finished = true;
        }

        private void append(MotionEvent event, int next) {
            // Do not replay overlapping history from the other copy into the guest.
            MotionEvent sample = last != null && event.getHistorySize() > 0
                    && event.getHistoricalEventTime(0) <= eventTime
                    ? MotionEvent.obtainNoHistory(event) : MotionEvent.obtain(event);
            MotionEvent tail = samples.peekLast();
            if (tail != null && tail.getActionMasked() == MotionEvent.ACTION_MOVE
                    && sample.getActionMasked() == MotionEvent.ACTION_MOVE) {
                samples.removeLast().recycle();
                queuedSamples--;
            }
            samples.addLast(sample);
            queuedSamples++;
            mergedStep = next;
            eventTime = Math.max(eventTime, event.getEventTime());
            if (last != null) last.recycle();
            int action = sample.getActionMasked();
            finished = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
            last = finished ? null : MotionEvent.obtain(sample);
        }

        void recycle() {
            for (MotionEvent sample : samples) sample.recycle();
            samples.clear();
            if (last != null) { last.recycle(); last = null; }
        }
    }

    void cancel() {
        revision++;
        for (Gesture gesture : gestures) gesture.recycle();
        gestures.clear();
        queuedSamples = 0;
        MotionEvent canceled = delivered;
        delivered = null;
        if (canceled != null) {
            canceled.setAction(MotionEvent.ACTION_CANCEL);
            try { touch.accept(canceled); }
            finally { canceled.recycle(); }
        }
    }
}
