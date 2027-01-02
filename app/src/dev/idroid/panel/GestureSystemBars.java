// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.annotation.TargetApi;
import android.graphics.Color;
import android.os.Build;
import android.os.CancellationSignal;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsAnimationControlListener;
import android.view.WindowInsetsAnimationController;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/** Owns the bars' surfaces as well as their icons while root owns the touch stream. */
@SuppressWarnings("deprecation")
@TargetApi(29)
final class GestureSystemBars {
    private final Window window;
    private boolean blocked;
    private int statusColor, navigationColor, dividerColor, barFlags;
    private boolean statusContrast, navigationContrast;
    private Control control;

    GestureSystemBars(Window window) { this.window = window; }

    void setBlocked(boolean blocked) {
        if (this.blocked == blocked) return;
        this.blocked = blocked;
        if (blocked) {
            statusColor = window.getStatusBarColor();
            navigationColor = window.getNavigationBarColor();
            dividerColor = window.getNavigationBarDividerColor();
            statusContrast = window.isStatusBarContrastEnforced();
            navigationContrast = window.isNavigationBarContrastEnforced();
            barFlags = window.getAttributes().flags & barMask();
            window.setFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS, barMask());
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
            window.setNavigationBarDividerColor(Color.TRANSPARENT);
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
            if (Build.VERSION.SDK_INT >= 30) {
                control = new Control(window);
                control.start();
            }
        } else {
            if (control != null) { control.stop(); control = null; }
            window.setFlags(barFlags, barMask());
            window.setStatusBarColor(statusColor);
            window.setNavigationBarColor(navigationColor);
            window.setNavigationBarDividerColor(dividerColor);
            window.setStatusBarContrastEnforced(statusContrast);
            window.setNavigationBarContrastEnforced(navigationContrast);
        }
    }

    private static int barMask() {
        return WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION
                | WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS;
    }

    /** Also called on captured DOWN: an OEM may have revoked control since the last swipe. */
    void keepHidden() {
        if (control != null) control.pin();
    }

    @TargetApi(30)
    private static final class Control {
        private final WindowInsetsController insets;
        private final View decor;
        private final int behavior;
        private Capture capture;
        private boolean active = true;
        private boolean queued, requesting, rejected;
        private int controllableTypes;
        private final Runnable retry = this::pinNow;

        Control(Window window) {
            insets = window.getInsetsController();
            decor = window.getDecorView();
            behavior = insets != null ? insets.getSystemBarsBehavior() : 0;
        }

        void start() {
            if (insets == null) return;
            insets.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_DEFAULT);
            insets.addOnControllableInsetsChangedListener(controllable);
            pin();
        }

        void stop() {
            active = false;
            clearPending();
            if (insets != null) insets.removeOnControllableInsetsChangedListener(controllable);
            Capture old = capture;
            capture = null;
            if (old != null) old.release();
            if (insets != null) insets.setSystemBarsBehavior(behavior);
        }

        private static int bars() { return WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars(); }

        void pin() {
            // InsetsController can notify us while cancelling an animation. Starting another
            // hide/control operation on that stack throws, so callbacks only queue work.
            if (!active || insets == null || queued) return;
            queued = true;
            decor.post(retry);
        }

        private void clearPending() {
            decor.removeCallbacks(retry);
            queued = false;
        }

        private void pinNow() {
            queued = false;
            if (!active || insets == null) return;
            if (capture == null) {
                Capture next = new Capture();
                capture = next;
                rejected = false;
                requesting = true;
                try {
                    insets.hide(bars());
                    // InputMonitor cannot stop WindowManager's separate edge-swipe observer. Hold the
                    // actual bar surfaces at hidden insets and zero alpha, including their backgrounds.
                    insets.controlWindowInsetsAnimation(bars(), -1, null, next.cancellation, next);
                } finally {
                    requesting = false;
                }
            } else if (capture.controller != null && capture.controller.isReady() && !capture.hidden) {
                capture.hidden = true;
                capture.hide();
            }
        }

        private final WindowInsetsController.OnControllableInsetsChangedListener controllable = (controller, types) -> {
            int available = types & bars();
            boolean changed = available != controllableTypes;
            controllableTypes = available;
            // Some frameworks repeat this notification as a request is rejected. Wait for
            // availability to change or a new touch rather than retrying our own notification.
            if (active && !requesting && available != 0 && (!rejected || changed)) pin();
        };

        private final class Capture implements WindowInsetsAnimationControlListener {
            final CancellationSignal cancellation = new CancellationSignal();
            WindowInsetsAnimationController controller;
            boolean hidden, releasing;

            void hide() { controller.setInsetsAndAlpha(controller.getHiddenStateInsets(), 0f, 0f); }

            void release() {
                if (releasing) return;
                releasing = true;
                decor.post(() -> {
                    releasing = false;
                    WindowInsetsAnimationController old = controller;
                    controller = null;
                    if (old != null && old.isReady()) old.finish(false);
                    cancellation.cancel();
                });
            }

            @Override public void onReady(WindowInsetsAnimationController controller, int types) {
                this.controller = controller;
                if (capture != this || !active) release();
                else pin();
            }

            @Override public void onFinished(WindowInsetsAnimationController controller) {
                this.controller = null;
                if (capture == this) { capture = null; pin(); }
            }

            @Override public void onCancelled(WindowInsetsAnimationController controller) {
                this.controller = null;
                if (capture == this) {
                    capture = null;
                    // A null controller means the request never obtained a surface. Wait for
                    // controllability or the next touch instead of spinning on a rejected request.
                    if (controller != null) pin();
                    else { rejected = true; clearPending(); }
                }
            }
        }
    }
}
