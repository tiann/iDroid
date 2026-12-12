// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Collections;

/**
 * The quick tray: a handle at the left or right edge of the panel (the middle of it at first),
 * a tap opening it into buttons for the app's Settings and iOS's Home, Back, app switcher and
 * Control Center. A hold of the handle is Home alone, without the tray coming open. A drag of
 * it moves it along the edge or to the other one; where it is left is remembered. The handle's
 * touch is the tray's alone: everywhere else the panel takes the touch as before.
 */
final class QuickTray extends FrameLayout {
    private static final String PREFS = "quick-tray", EDGE = "edge", POSITION = "position";
    private static final int EDGE_LEFT = 0, EDGE_RIGHT = 1;
    private static final long COLLAPSE_MS = 4000;
    /** A hold's length: Android's own long press. */
    private static final long HOLD_MS = ViewConfiguration.getLongPressTimeout();

    private final PanelView panel;
    private final LinearLayout dock;
    private final LinearLayout actions;
    private final TextView handle;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final int slop;
    private final float density;

    private int edge;          // EDGE_LEFT or EDGE_RIGHT
    private float position;    // the dock's centre, of the height: 0 at the top, 1 at the bottom
    private boolean open;
    private boolean dragging;
    private boolean held;      // the hold under way, and it has done its Home
    private boolean settling;  // the dock is on its way to where the drag released it
    private boolean touching;  // a finger is on the handle
    private ValueAnimator settle;
    private int excludedW, excludedH;  // the handle's system gesture exclusion in force
    private float downX, downY, startX, startY;

    private final Runnable collapse = () -> setOpen(false);
    private final Runnable update = this::updateVisibility;
    /** A finger still on the handle where the hold's time is up: Home, not the tray. */
    private final Runnable hold;

    QuickTray(Context context, PanelView panel) {
        super(context);
        this.panel = panel;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        density = context.getResources().getDisplayMetrics().density;
        hold = () -> {
            if (dragging || held || !touching) return;
            held = true;
            haptic();
            panel.quickHome();
        };

        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        edge = prefs.getInt(EDGE, EDGE_RIGHT) == EDGE_LEFT ? EDGE_LEFT : EDGE_RIGHT;
        position = Math.max(0f, Math.min(1f, prefs.getFloat(POSITION, 0.5f)));

        dock = new LinearLayout(context);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setGravity(Gravity.CENTER_VERTICAL);
        // A background, even a transparent one, makes the dock's rectangle opaque to the
        // window's transparent region (View.gatherTransparentRegion): the panel is a
        // SurfaceView, and this region is the hole its surface shows through. It is computed
        // only by a layout pass (ViewRootImpl.performTraversals), so the dock's whole area,
        // where the tray slides, is kept out of it here once, and the tray then needs no
        // relayout to appear or to slide. Without it, the tray's pixels are never composited.
        dock.setBackgroundColor(0x00000000);
        addView(dock, new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        actions = new LinearLayout(context);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setPadding(dp(6), dp(6), dp(6), dp(6));
        actions.setBackground(round(0xEE17232D, dp(16)));
        // Its padding and the gaps between the buttons are the tray's too: a tap there must
        // not go through to the iOS control it hides. The rest of the overlay is transparent
        // and takes no touch.
        actions.setClickable(true);
        actions.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        actions.addView(action(R.drawable.ic_tray_settings, R.string.tray_settings, this::settings), actionParams(false));
        actions.addView(action(R.drawable.ic_tray_home, R.string.tray_home, panel::quickHome), actionParams(true));
        actions.addView(action(R.drawable.ic_tray_back, R.string.tray_back, panel::quickBack), actionParams(true));
        actions.addView(action(R.drawable.ic_tray_switcher, R.string.tray_switcher, panel::quickSwitcher), actionParams(true));
        actions.addView(action(R.drawable.ic_tray_control, R.string.tray_control_center, panel::quickControlCenter), actionParams(true));

        handle = new TextView(context);
        handle.setTextSize(18);
        handle.setTextColor(0xFFC7D0D8);
        handle.setGravity(Gravity.CENTER);
        handle.setTypeface(Typeface.DEFAULT_BOLD);
        handle.setBackground(round(0xCC17232D, dp(13)));
        handle.setContentDescription(context.getText(R.string.tray_open));
        handle.setOnClickListener(v -> toggle());
        handle.setOnTouchListener(this::onHandleTouch);

        rebuildDock();
        panel.setIosStateListener(update);
    }

    private ImageButton action(int icon, int label, Runnable run) {
        ImageButton b = new ImageButton(getContext());
        b.setImageResource(icon);
        b.setBackground(round(0x33FFFFFF, dp(24)));
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        b.setContentDescription(getContext().getText(label));
        b.setTooltipText(getContext().getText(label));
        b.setOnClickListener(v -> {
            haptic();
            run.run();
            if (open) {
                main.removeCallbacks(collapse);
                main.postDelayed(collapse, COLLAPSE_MS);
            }
        });
        return b;
    }

    private LinearLayout.LayoutParams actionParams(boolean gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(48));
        if (gap) lp.topMargin = dp(4);
        return lp;
    }

    /** The dock's children in the order of the edge: the handle at it, the tray reaching in. */
    private void rebuildDock() {
        dock.removeAllViews();
        if (edge == EDGE_LEFT) {
            dock.addView(handle, new LinearLayout.LayoutParams(dp(26), dp(88)));
            dock.addView(actions, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        } else {
            dock.addView(actions, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
            dock.addView(handle, new LinearLayout.LayoutParams(dp(26), dp(88)));
        }
        handle.setText(open ? (edge == EDGE_LEFT ? "‹" : "›") : (edge == EDGE_LEFT ? "›" : "‹"));
        handle.setContentDescription(getContext().getText(open ? R.string.tray_close : R.string.tray_open));
        applyTrayOffset(false);
        post(this::place);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (!dragging && !settling) place();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        if (!dragging) place();
    }

    /** The dock where the edge and the remembered position say: at the edge, its centre at `position`. */
    private void place() {
        int width = getWidth(), height = getHeight();
        int dockW = dock.getWidth(), dockH = dock.getHeight();
        if (width <= 0 || height <= 0 || dockW <= 0 || dockH <= 0) return;
        float margin = dp(4);
        float top = position * height - dockH / 2f;
        top = Math.max(margin, Math.min(height - dockH - margin, top));
        dock.setTranslationX(edge == EDGE_LEFT ? 0 : width - dockW);
        dock.setTranslationY(top);
        applyTrayOffset(false);
        refreshHandleExclusion();
    }

    /**
     * The handle is ours, not Android's: a drag that begins on it must not become the system's
     * back gesture (a horizontal one at either edge is, and the handle lives in it). On the
     * right edge the handle excludes itself; on the left the edge's exclusion is the panel's
     * (it lets iOS have the edge), and it moves its band to the handle instead: the edge has
     * 200 dp of exclusion in all and the handle must fit in it.
     */
    @android.annotation.TargetApi(29)
    private void refreshHandleExclusion() {
        int w = handle.getWidth(), h = handle.getHeight();
        boolean shown = w > 0 && h > 0 && getVisibility() == VISIBLE;
        Rect where = null;
        if (shown) {
            int[] at = new int[2];
            handle.getLocationInWindow(at);
            where = new Rect(at[0], at[1], at[0] + w, at[1] + h);
        }
        panel.setTrayHandle(where);
        if (Build.VERSION.SDK_INT < 29) return;
        if (!shown || edge == EDGE_LEFT) {  // the left edge's band is the panel's
            if (excludedW != 0 || excludedH != 0) {
                excludedW = excludedH = 0;
                handle.setSystemGestureExclusionRects(Collections.emptyList());
            }
            return;
        }
        if (w == excludedW && h == excludedH) return;
        excludedW = w;
        excludedH = h;
        handle.setSystemGestureExclusionRects(Collections.singletonList(new Rect(0, 0, w, h)));
    }

    /**
     * Where the tray's part of the dock is: opened, against the handle; closed, past the edge,
     * out of sight. It slides rather than going INVISIBLE, so that the motion is the whole of
     * the change; the dock's rectangle (see its background) already covers where it slides.
     */
    private void applyTrayOffset(boolean animate) {
        int trayW = actions.getWidth() > 0 ? actions.getWidth() : dp(60);
        int handleW = handle.getWidth() > 0 ? handle.getWidth() : dp(26);
        float closed = edge == EDGE_LEFT ? -(trayW + handleW) : trayW + handleW;
        actions.animate().cancel();
        if (animate) actions.animate().translationX(open ? 0 : closed).setDuration(160).start();
        else actions.setTranslationX(open ? 0 : closed);
    }

    private void toggle() {
        haptic();
        setOpen(!open);
    }

    /**
     * The app's settings, which the tray opens over (MainActivity is behind the panel): the
     * settings screen has a task of its own, so opening it leaves iOS's task as it is.
     */
    private void settings() {
        getContext().startActivity(new Intent(getContext(), SettingsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void setOpen(boolean want) {
        if (open == want) return;
        open = want;
        main.removeCallbacks(collapse);
        handle.setText(open ? (edge == EDGE_LEFT ? "‹" : "›") : (edge == EDGE_LEFT ? "›" : "‹"));
        handle.setContentDescription(getContext().getText(open ? R.string.tray_close : R.string.tray_open));
        actions.setImportantForAccessibility(open
                ? IMPORTANT_FOR_ACCESSIBILITY_YES : IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        applyTrayOffset(true);
        if (open) main.postDelayed(collapse, COLLAPSE_MS);
    }

    private boolean onHandleTouch(View v, MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getRawX();
                downY = e.getRawY();
                startX = dock.getTranslationX();
                startY = dock.getTranslationY();
                dragging = false;
                held = false;
                touching = true;
                if (settle != null) settle.cancel();
                main.removeCallbacks(collapse);
                // A finger resting on the handle is a hold: Home. One that moves past the slop
                // before the time is up is a drag's instead, and the hold is dropped in MOVE.
                main.postDelayed(hold, HOLD_MS);
                v.setPressed(true);
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                if (!dragging && Math.hypot(dx, dy) > slop) {
                    main.removeCallbacks(hold);  // moved before the hold's time: a drag, not a hold
                    dragging = true;
                    v.setPressed(false);
                    if (open) setOpen(false);  // a drag begins from the collapsed handle
                    haptic();
                }
                if (dragging) {
                    int width = getWidth(), height = getHeight();
                    int dockW = dock.getWidth(), dockH = dock.getHeight();
                    float x = startX + dx, y = startY + dy;
                    x = Math.max(0, Math.min(Math.max(0, width - dockW), x));
                    y = Math.max(0, Math.min(Math.max(0, height - dockH), y));
                    dock.setTranslationX(x);
                    dock.setTranslationY(y);
                    // The transparent region follows a layout, not a translation: the handle
                    // would stop being composited where it is dragged to without this.
                    requestLayout();
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                v.setPressed(false);
                touching = false;
                main.removeCallbacks(hold);
                if (dragging) snap();
                else if (!held) v.performClick();  // a tap: the tray opens, or closes
                return true;
            case MotionEvent.ACTION_CANCEL:
                v.setPressed(false);
                touching = false;
                main.removeCallbacks(hold);
                if (dragging) snap();
                return true;
            default:
                return false;
        }
    }

    /** Where the drag left it: the nearer edge, its centre kept; and remembered. */
    private void snap() {
        dragging = false;
        int width = getWidth(), height = getHeight();
        if (width <= 0 || height <= 0) return;
        float fromX = dock.getTranslationX(), fromY = dock.getTranslationY();
        int dockW = dock.getWidth(), dockH = dock.getHeight();
        int newEdge = fromX + dockW / 2f < width / 2f ? EDGE_LEFT : EDGE_RIGHT;
        position = Math.max(0f, Math.min(1f, (fromY + dockH / 2f) / height));
        boolean moved = newEdge != edge;
        edge = newEdge;
        getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(EDGE, edge).putFloat(POSITION, position).apply();
        if (moved) rebuildDock();
        place();
        final float toX = dock.getTranslationX(), toY = dock.getTranslationY();
        dock.setTranslationX(fromX);
        dock.setTranslationY(fromY);
        settling = true;
        ValueAnimator move = ValueAnimator.ofFloat(0f, 1f);
        settle = move;
        move.setDuration(140);
        move.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            dock.setTranslationX(fromX + (toX - fromX) * f);
            dock.setTranslationY(fromY + (toY - fromY) * f);
            requestLayout();  // the transparent region follows a layout, not a translation
        });
        move.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator a) {
                if (settle != a) return;  // cancelled for a touch that took over
                settle = null;
                settling = false;
                if (!touching) place();  // exact, and the panel's side band follows the handle
            }
        });
        move.start();
        haptic();
    }

    /** The setting (SettingsActivity): the tray is off until asked for, as picture-in-picture is. */
    private boolean enabled() {
        return getContext().getSharedPreferences("panel", Context.MODE_PRIVATE)
                .getBoolean(MainActivity.TRAY, false);
    }

    /** The setting may have changed while the app was behind the settings screen. */
    void refresh() {
        updateVisibility();
    }

    /** The handle is there while the setting is on and iOS is on the panel; a link that goes takes the tray with it. */
    private void updateVisibility() {
        boolean shown = enabled() && panel.showsIos();
        if (!shown) setOpen(false);
        setVisibility(shown ? VISIBLE : INVISIBLE);
        // The panel is a SurfaceView: where this window is not transparent is worked out by a
        // layout pass, so the dock's rectangle enters the transparent region only through one.
        if (shown) requestLayout();
        refreshHandleExclusion();
    }

    private void haptic() {
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    private static GradientDrawable round(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }
}
