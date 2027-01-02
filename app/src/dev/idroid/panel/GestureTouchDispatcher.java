// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.view.MotionEvent;
import android.view.View;

/** Dispatches display-space monitor events without reentering DecorView's Android gestures. */
final class GestureTouchDispatcher {
    private final View content, panel;
    private final int[] location = new int[2];
    private View target;
    private MotionEvent last;

    GestureTouchDispatcher(View content, View panel) {
        this.content = content;
        this.panel = panel;
    }

    void dispatch(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            cancel();
            // Preserve buttons and overlays in the content hierarchy. A monitor also sees the
            // glass beyond a temporarily inset/clipped content view: keep that edge gesture on
            // the panel from DOWN through UP rather than dropping its first sample.
            target = content;
        } else if (target == null) {
            return;  // a session must start with a fresh DOWN
        }
        if (last != null) last.recycle();
        last = MotionEvent.obtain(event);
        if (!deliver(target, event) && action == MotionEvent.ACTION_DOWN && target != null) {
            target = panel;
            deliver(panel, event);
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) clear();
    }

    private boolean deliver(View view, MotionEvent event) {
        view.getLocationOnScreen(location);
        MotionEvent local = MotionEvent.obtain(event);
        local.offsetLocation(-location[0], -location[1]);
        try { return view.dispatchTouchEvent(local); }
        finally { local.recycle(); }
    }

    void cancel() {
        View old = target;
        target = null;
        if (old != null && last != null) {
            MotionEvent canceled = MotionEvent.obtain(last);
            clear();
            canceled.setAction(MotionEvent.ACTION_CANCEL);
            try { deliver(old, canceled); }
            finally { canceled.recycle(); }
        } else clear();
    }

    private void clear() {
        target = null;
        if (last != null) { last.recycle(); last = null; }
    }
}
