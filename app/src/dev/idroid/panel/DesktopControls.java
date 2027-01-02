// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

import dev.idroid.panel.ui.Floating;

/**
 * A desktop monitor's window's controls (Samsung DeX, or another display in desktop windowing;
 * DesktopWindow.onDesktop): iDroid's settings, for every system, and for an iPhone or iPad iOS's
 * Home and App Switcher, whose swipes up from the bottom edge a mouse makes badly.
 *
 * The controls are in the window's caption bar where Android lets an app draw there (Android
 * 15's transparent caption, after its own leading buttons, claimed from its drag by the system
 * gesture exclusion), and otherwise (a full-screen window has no caption) behind a pull-down
 * handle over the top of the panel, which keeps the whole height; nowhere off a desktop.
 */
final class DesktopControls {
    private static final String PREFS = "desktop-window";
    /** How long the pulled-down controls stay after the last use. */
    private static final long DROP_SHOWN_MS = 5000;
    /** Between the caption's own button clusters, before our first control. */
    private static final int LEADING_GAP_DP = 8;

    private final MainActivity activity;
    private final View content;
    private final FrameLayout bar;
    /** An iPhone or iPad: Home and App Switcher are in its controls. */
    private final boolean turns;
    private final Device device;
    private LinearLayout choices;
    /**
     * Over the top of the panel where the caption has no room for an iPhone's or iPad's choices:
     * a handle, and below it the choices when pulled down (`pill`).
     */
    private final LinearLayout drop;
    private final FrameLayout pill;
    private boolean dropOpen;
    /** The window's performance readout, kept below the caption and the handle (place). */
    private final PerformanceOverlay performance;
    /** A pull on the handle opened the choices: its release does not close them again. */
    private boolean pulled;
    private final Runnable closeDrop = () -> setDropOpen(false);

    /** The caption's own buttons' width, noted (captionRoom) for the next window's first shape. */
    private static final String CAPTION_BUTTONS = "caption-buttons";
    /** Their width until one is seen: Samsung DeX's (324 at 160 dpi), its app icon and menu, and minimise to close. */
    private static final int CAPTION_BUTTONS_DP = 330;

    /**
     * How wide a desktop window of device's must be for its controls to fit in the caption beside
     * the caption's own buttons (captionRoom), in pixels; 0 for one with no row to fit (the
     * Mac's settings alone, or before Android 15, whose caption the app cannot draw in: place).
     * The caption's buttons are the window's where it says, else the last ones seen, else
     * Samsung DeX's.
     */
    static int captionWidth(android.app.Activity a, android.view.WindowMetrics now, Device device) {
        if (!turns(device) || Build.VERSION.SDK_INT < 35) return 0;
        float dp = a.getResources().getDisplayMetrics().density;
        int own = 0;
        if (Build.VERSION.SDK_INT >= 35) {
            int width = now.getBounds().width();
            for (Rect r : now.getWindowInsets().getBoundingRects(WindowInsets.Type.captionBar()))
                own += r.width() < width ? r.width() : 0;
        }
        if (own <= 0) own = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(CAPTION_BUTTONS, 0);
        if (own <= 0) own = Math.round(CAPTION_BUTTONS_DP * dp);
        int buttons = 3;  // Home, App Switcher, settings (buildChoices)
        return own + Math.round((LEADING_GAP_DP + buttons * 36 + (buttons - 1) * 8 + LEADING_GAP_DP) * dp);
    }

    /** Whether device has iOS's Home and App Switcher: an iPhone, of either release, or the iPad. */
    static boolean turns(Device device) {
        return device.ios();
    }

    /**
     * `content` is the view the panel is in, moved down below the bar while it shows; `root` the
     * window's content frame holding it.
     */
    DesktopControls(MainActivity activity, Device device, FrameLayout root, View content,
            PerformanceOverlay performance) {
        this.activity = activity;
        this.turns = turns(device);
        this.device = device;
        this.content = content;
        this.performance = performance;
        bar = new FrameLayout(activity);
        bar.setVisibility(View.GONE);
        bar.setBackgroundColor(0xff000000);
        pill = new FrameLayout(activity);
        pill.setVisibility(View.GONE);
        drop = new LinearLayout(activity);
        drop.setVisibility(View.GONE);
        drop.setOrientation(LinearLayout.VERTICAL);
        drop.setGravity(Gravity.CENTER_HORIZONTAL);
        buildDrop();
        buildChoices();
        bar.setOnApplyWindowInsetsListener((v, insets) -> {
            place(insets);
            return insets;
        });
        root.addView(bar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP));
        root.addView(drop, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
    }

    /**
     * The handle and the pill the choices are pulled down in, sized for the display's density as
     * it is now: built again when it changes (densityChanged).
     */
    private void buildDrop() {
        drop.removeAllViews();
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(Floating.BAR);
        pillBg.setCornerRadius(dp(18));
        pill.setBackground(pillBg);
        pill.setPadding(dp(6), dp(4), dp(6), dp(4));
        drop.addView(handle(), new LinearLayout.LayoutParams(dp(56), dp(16)));
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        pl.topMargin = dp(4);
        drop.addView(pill, pl);
    }

    /**
     * The pull-down handle: a notch hanging from the top edge, as the Mac's key bar has (MacControls).
     * A click (a screen reader's or switch access's too), or a pull down, shows the choices; a
     * click hides them.
     */
    private View handle() {
        FrameLayout zone = new FrameLayout(activity);  // larger than the notch, to be easy to hit
        View notch = new View(activity);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF000000);
        float r = dp(6);
        bg.setCornerRadii(new float[] {0, 0, 0, 0, r, r, r, r});  // rounded below, away from the top
        notch.setBackground(bg);
        zone.addView(notch, new FrameLayout.LayoutParams(dp(56), dp(8),
                Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        View grabber = new View(activity);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0x66FFFFFF);
        g.setCornerRadius(dp(1));
        grabber.setBackground(g);
        FrameLayout.LayoutParams gl = new FrameLayout.LayoutParams(dp(22), dp(2),
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        gl.topMargin = dp(3);
        zone.addView(grabber, gl);
        String says = activity.getString(R.string.desktop_controls_handle);
        zone.setContentDescription(says);
        zone.setTooltipText(says);
        zone.setFocusable(false);
        zone.setOnClickListener(v -> setDropOpen(!dropOpen));
        zone.setOnTouchListener(new View.OnTouchListener() {
            private float downY;

            @Override
            public boolean onTouch(View v, android.view.MotionEvent e) {
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        downY = e.getRawY();
                        pulled = false;
                        return true;
                    case android.view.MotionEvent.ACTION_MOVE:
                        if (!dropOpen && e.getRawY() - downY >= dp(12)) {
                            pulled = true;
                            setDropOpen(true);
                        }
                        return true;
                    case android.view.MotionEvent.ACTION_UP:
                        if (!pulled && Math.abs(e.getRawY() - downY) < dp(12)) v.performClick();
                        return true;
                    default:
                        return true;
                }
            }
        });
        return zone;
    }

    /** The pulled-down choices shown or hidden; shown, they go again after a while unused. */
    private void setDropOpen(boolean open) {
        dropOpen = open;
        pill.setVisibility(open ? View.VISIBLE : View.GONE);
        pill.removeCallbacks(closeDrop);
        if (open) pill.postDelayed(closeDrop, DROP_SHOWN_MS);
    }

    /** A pulled-down choice was used: they stay a while longer. */
    private void used() {
        if (!dropOpen) return;
        pill.removeCallbacks(closeDrop);
        pill.postDelayed(closeDrop, DROP_SHOWN_MS);
    }

    /**
     * The window has its content (after setContentView): the caption is asked for from the start,
     * as a desktop window (Samsung DeX) lays the app out below its caption, and reports none,
     * until the app says it draws there. Asked for wherever the app opens: a window moved to a
     * monitor later is no different from one opened there.
     */
    void attached() {
        if (Build.VERSION.SDK_INT < 35) return;
        WindowInsetsController c = activity.getWindow().getInsetsController();
        if (c == null) return;
        int flag = WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND;
        c.setSystemBarsAppearance(flag, flag);
    }

    /** The window may have moved display, or become or stopped being a desktop one. */
    void windowChanged() {
        attached();
        bar.requestApplyInsets();
    }

    /** The window's density changed (it moved display): the controls are sized afresh. */
    void densityChanged() {
        boolean open = dropOpen;
        buildDrop();
        buildChoices();
        setDropOpen(open);
        bar.requestApplyInsets();
    }

    /**
     * The choices, sized for the display's density as it is now: built again when it changes, as
     * moving between the phone's screen and a desktop monitor does without a new activity.
     */
    private void buildChoices() {
        if (choices != null && choices.getParent() != null) ((ViewGroup) choices.getParent()).removeView(choices);
        choices = new LinearLayout(activity);
        choices.setOrientation(LinearLayout.HORIZONTAL);
        if (turns) {
            // iOS's gestures from the bottom edge, which a mouse makes badly (a press dragged
            // from the very edge, where a desktop window resizes): Home, and the app switcher.
            say(control(R.drawable.nav_home, v -> activity.iosHome()), R.string.desktop_home);
            say(control(R.drawable.ic_tray_switcher, v -> activity.iosAppSwitcher()), R.string.nav_switcher);
        }
        ImageView settings = control(R.drawable.nav_settings, v -> openSettings());
        String says = activity.getString(R.string.desktop_settings);
        settings.setContentDescription(says);
        settings.setTooltipText(says);
        // In the caption every press drags the window, unless the app claims the spot: desktop
        // windowing gives the app what falls in its system-gesture exclusion rects.
        if (Build.VERSION.SDK_INT >= 29)
            choices.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                    v.setSystemGestureExclusionRects(java.util.Collections.singletonList(new Rect(0, 0, r - l, b - t))));
        bar.addView(choices, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(28), Gravity.CENTER));
    }

    /** v density-independent pixels in pixels, at the window's density as it is now. */
    private int dp(float v) {
        return Math.round(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_DIP, v,
                activity.getResources().getDisplayMetrics()));
    }

    /** Names a button for its tooltip and a screen reader. */
    private void say(ImageView b, int words) {
        String says = activity.getString(words);
        b.setContentDescription(says);
        b.setTooltipText(says);
    }

    /** A round button of the caption's size, after the last, its icon in the words' colour. */
    private ImageView control(int icon, View.OnClickListener click) {
        ImageView b = new ImageView(activity);
        if (icon != 0) b.setImageResource(icon);
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        b.setColorFilter(Floating.INK);
        b.setBackground(track());
        b.setOnClickListener(v -> {
            used();
            click.onClick(v);
        });
        b.setOnHoverListener((v, e) -> {
            used();
            return false;
        });
        b.setFocusable(false);  // a mouse's, not the keyboard's: no focus outline, typing stays iOS's
        b.setDefaultFocusHighlightEnabled(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.MATCH_PARENT);
        if (choices.getChildCount() > 0) lp.leftMargin = dp(8);
        choices.addView(b, lp);
        return b;
    }

    private void openSettings() {
        openSettings(activity);
    }

    /** iDroid's settings, in a window of their own, as the quick actions open them. */
    static void openSettings(MainActivity activity) {
        activity.unpinIfPinned();
        activity.startActivity(new android.content.Intent(activity, SettingsActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** A control's round key, as the other buttons over a running system have (Floating). */
    private android.graphics.drawable.Drawable track() {
        return Floating.button(activity, 14);
    }

    /**
     * Shown in a desktop window only. In the caption bar where Android 15 or later gives one and
     * there is room beside its buttons, else behind a pull-down handle over the panel's top; the
     * panel's view is moved down by the caption only, so it keeps the rest of the height.
     */
    private void place(WindowInsets insets) {
        boolean show = DesktopWindow.onDesktop(activity);
        int caption = Build.VERSION.SDK_INT >= 30 ? insets.getInsets(WindowInsets.Type.captionBar()).top : 0;
        int leading = -1;  // where the caption's leading buttons end; -1: not in the caption
        if (show && caption > 0 && Build.VERSION.SDK_INT >= 35) leading = captionRoom(insets);
        boolean inCaption = leading >= 0;
        // A caption (the phone's own desktop windowing too) is kept clear of iOS. Without room in
        // it, an iPhone's or iPad's choices are behind a pull-down handle over the top of the
        // panel, which keeps the height; settings alone (the Mac's) are left out there.
        int height = caption;
        boolean floating = show && !inCaption && turns;
        ViewGroup into = floating ? pill : bar;
        if (choices.getParent() != into) {
            if (choices.getParent() != null) ((ViewGroup) choices.getParent()).removeView(choices);
            into.addView(choices, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(28), Gravity.CENTER));
        }
        if (!floating && dropOpen) setDropOpen(false);
        drop.setVisibility(floating ? View.VISIBLE : View.GONE);
        if (floating) {
            FrameLayout.LayoutParams dl = (FrameLayout.LayoutParams) drop.getLayoutParams();
            if (dl.topMargin != caption) {
                dl.topMargin = caption;
                drop.setLayoutParams(dl);
            }
        }
        choices.setVisibility(show && (inCaption || turns) ? View.VISIBLE : View.GONE);
        if (!floating) {
            FrameLayout.LayoutParams cp = (FrameLayout.LayoutParams) choices.getLayoutParams();
            int gravity = Gravity.START | Gravity.CENTER_VERTICAL;
            int margin = inCaption ? leading + dp(LEADING_GAP_DP) : 0;
            if (cp.gravity != gravity || cp.leftMargin != margin) {
                cp.gravity = gravity;
                cp.leftMargin = margin;
                choices.setLayoutParams(cp);
            }
        }
        bar.setBackgroundColor(inCaption ? 0 : 0xff000000);  // the caption is drawn over either
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) bar.getLayoutParams();
        if (lp.height != height) {
            lp.height = height;
            bar.setLayoutParams(lp);
        }
        bar.setVisibility(height > 0 ? View.VISIBLE : View.GONE);
        ViewGroup.MarginLayoutParams c = (ViewGroup.MarginLayoutParams) content.getLayoutParams();
        if (c.topMargin != height) {
            c.topMargin = height;
            content.setLayoutParams(c);
        }
        // The performance readout, a sibling at the top as the handle is, starts below both.
        if (performance != null) performance.reserveTop(height + (floating ? dp(16) : 0));
    }

    /** The choices' width as the caption's row. */
    private int rowWidth() {
        int shown = 0;
        for (int i = 0; i < choices.getChildCount(); i++)
            if (choices.getChildAt(i).getVisibility() != View.GONE) shown++;
        return shown == 0 ? 0 : shown * dp(36) + (shown - 1) * dp(8);
    }

    /**
     * Where the caption's leading buttons (DeX: the app's icon and its menu chevron) end, where
     * the choice fits between them and the trailing ones (minimise to close); -1 where it does
     * not. The clusters are told by the edge they hug, not the
     * half they start in: in a narrow window the trailing one starts left of the middle.
     */
    @android.annotation.TargetApi(35)
    private int captionRoom(WindowInsets insets) {
        // The window's own width, as the caption's rects are given in: on a resize the insets come
        // before the views are laid out at the new size, so the root view's is still the old one's.
        int width = activity.getWindowManager().getCurrentWindowMetrics().getBounds().width();
        if (width <= 0) return -1;
        int leading = 0, trailing = width;
        for (Rect r : insets.getBoundingRects(WindowInsets.Type.captionBar())) {
            if (r.left <= 0) leading = Math.max(leading, r.right);
            if (r.right >= width) trailing = Math.min(trailing, r.left);
        }
        int own = leading + width - trailing;  // the caption's own buttons, for a window's first shape
        if (own > 0 && own != activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(CAPTION_BUTTONS, 0))
            activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(CAPTION_BUTTONS, own).apply();
        // The window stays draggable by the caption's free parts, which the gap is not the only one
        // of: DeX keeps room unused beside its own buttons in the trailing cluster.
        int need = dp(LEADING_GAP_DP) + rowWidth();
        return trailing - leading >= need ? leading : -1;
    }
}
