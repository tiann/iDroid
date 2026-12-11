// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.PopupWindow;

/** A panel control: no Android overlay permission, and its touches never enter iOS. */
final class QuickButton extends ImageButton {
    private final FrameLayout panel;
    // A button-sized application window, above the SurfaceView. Its position and its
    // composited area move together; it neither takes focus nor intercepts outside touches.
    private final PopupWindow window;
    private final int size, margin, slop;
    private int posX, posY;
    private float downX, downY, fromX, fromY, dragX, dragY, heightFraction;
    private int insetLeft, insetTop, insetRight, insetBottom;
    private boolean dragging, dockRight;

    QuickButton(FrameLayout panel, OnClickListener click) {
        super(panel.getContext());
        this.panel = panel;
        Context c = getContext();
        float dp = getResources().getDisplayMetrics().density;
        size = Math.round(48 * dp);
        margin = Math.round(12 * dp);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        SharedPreferences prefs = PanelSettings.prefs(c);
        dockRight = prefs.contains("button-x") ? prefs.getFloat("button-x", 1f) >= .5f
                : prefs.getBoolean("button-right", true);
        heightFraction = prefs.getFloat("button-height", .55f);
        setBackgroundColor(Color.TRANSPARENT);
        setImageResource(R.drawable.quick_button);
        setPadding(0, 0, 0, 0);
        setContentDescription(c.getString(R.string.quick_actions));
        setOnClickListener(click);
        window = new PopupWindow(this, size, size, false);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        window.setAnimationStyle(0);
        if (android.os.Build.VERSION.SDK_INT >= 29) window.setIsLaidOutInScreen(true);
        panel.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { panel.post(QuickButton.this::place); }
            @Override public void onViewDetachedFromWindow(View v) { dragging = false; window.dismiss(); }
        });
        panel.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> place());
        panel.setOnApplyWindowInsetsListener((v, insets) -> {
            int l = insets.getSystemWindowInsetLeft(), t = insets.getSystemWindowInsetTop();
            int r = insets.getSystemWindowInsetRight(), b = insets.getSystemWindowInsetBottom();
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                DisplayCutout cut = insets.getDisplayCutout();
                if (cut != null) {
                    l = Math.max(l, cut.getSafeInsetLeft()); t = Math.max(t, cut.getSafeInsetTop());
                    r = Math.max(r, cut.getSafeInsetRight()); b = Math.max(b, cut.getSafeInsetBottom());
                }
            }
            if (l != insetLeft || t != insetTop || r != insetRight || b != insetBottom) {
                insetLeft = l; insetTop = t; insetRight = r; insetBottom = b;
                place();
            }
            return insets;
        });
    }

    private int minX() { return insetLeft + margin; }
    private int minY() { return insetTop + margin; }
    private int maxX(int w) { return Math.max(minX(), w - insetRight - size - margin); }
    private int maxY(int h) { return Math.max(minY(), h - insetBottom - size - margin); }
    private static int clamp(float pos, int min, int max) { return Math.max(min, Math.min(max, Math.round(pos))); }

    private void place() {
        if (!panel.isAttachedToWindow() || panel.getWidth() == 0 || panel.getHeight() == 0) return;
        int w = panel.getWidth(), h = panel.getHeight();
        posX = dragging ? clamp(dragX, minX(), maxX(w)) : dockRight ? maxX(w) : minX();
        posY = clamp(dragging ? dragY : minY() + heightFraction * (maxY(h) - minY()), minY(), maxY(h));
        if (window.isShowing()) window.update(posX, posY, -1, -1);
        else window.showAtLocation(panel, Gravity.TOP | Gravity.LEFT, posX, posY);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (!isEnabled()) return true;
        float x = e.getRawX(), y = e.getRawY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = x; downY = y; fromX = posX; fromY = posY; dragging = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (Math.hypot(x - downX, y - downY) > slop) dragging = true;
                if (dragging) {
                    dragX = fromX + x - downX; dragY = fromY + y - downY;
                    place();
                }
                break;
            case MotionEvent.ACTION_UP:
                if (!dragging) { performClick(); break; }
                int maxX = maxX(panel.getWidth()), maxY = maxY(panel.getHeight());
                dockRight = clamp(fromX + x - downX, minX(), maxX) >= (minX() + maxX) / 2f;
                if (maxY > minY()) heightFraction = (clamp(fromY + y - downY, minY(), maxY) - minY()) / (float)(maxY - minY());
                PanelSettings.prefs(getContext()).edit().remove("button-x").putBoolean("button-right", dockRight)
                        .putFloat("button-height", heightFraction).apply();
                // Fall through: lay out the button at its saved edge and height.
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                place();
                break;
            default: break;
        }
        return true;
    }

    @Override public boolean performClick() { return super.performClick(); }
}
