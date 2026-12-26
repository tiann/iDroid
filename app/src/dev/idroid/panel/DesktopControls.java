// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

/**
 * A desktop monitor's window's controls (Samsung DeX, or another display in desktop windowing;
 * DesktopWindow.onDesktop): iDroid's settings, for every system, and for an iPhone or iPad which
 * way up it is held.
 *
 * Which way up: Portrait or Landscape (DesktopShape), one button showing the way it is held and
 * turning it. A monitor never turns, so there is nothing to follow: this is how a game or a page
 * is turned. A window opened after is shaped for the choice (DesktopWindow); one already open
 * keeps its size, as an app may not resize it. Ctrl+Alt+R turns it as well.
 *
 * The controls are in the window's caption bar where Android lets an app draw there (Android
 * 15's transparent caption, after its own leading buttons, claimed from its drag by the system
 * gesture exclusion), and otherwise (a full-screen window has no caption) behind a pull-down
 * handle over the top of the panel, which keeps the whole height; nowhere off a desktop.
 */
final class DesktopControls {
    /**
     * Controls of the system's own put in the middle of the caption where they fit between its
     * button clusters and ours (the Mac's keys, MacControls), and otherwise left where they were.
     */
    interface Center {
        /** The controls, in a view of their own: moved into the caption, and back out of it. */
        View view();

        /** Now in the caption, or not: false is said once they are out of it. */
        void placed(boolean inCaption);

        /** The caption's settings button is not shown (a full-screen window has no caption): true. */
        void settingsElsewhere(boolean elsewhere);

        /** `resized` is run when the controls' width changes, so where they go is decided again. */
        void setOnResized(Runnable resized);
    }

    private static final String PREFS = "desktop-window", ORIENTATION = "orientation";
    /** How long the pulled-down controls stay after the last use. */
    private static final long DROP_SHOWN_MS = 5000;
    /** Between the caption's own button clusters, before our first control. */
    private static final int LEADING_GAP_DP = 8;
    private static final int[] LABELS = {R.string.desktop_orientation_portrait, R.string.desktop_orientation_landscape};
    private static final int[] ICONS = {R.drawable.nav_portrait,
            R.drawable.nav_landscape};

    private final MainActivity activity;
    private final View content;
    private final Runnable changed;
    private final Ui ui;
    private final FrameLayout bar;
    /** Whether the device's picture turns with it held (iPhone, iPad): the orientation is chosen. */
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
    /** The edge the handle hangs from: MacControls' setting, for every system (EDGES). */
    private int edge = TOP;
    private static final int TOP = 0, LEFT = 1, RIGHT = 2;
    private final android.content.SharedPreferences panelPrefs;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener edgeChanged =
            (prefs, key) -> {
                if (key == null || MacControls.PREF_BAR_EDGE.equals(key)) applyEdge();
            };
    private final Runnable closeDrop = () -> setDropOpen(false);
    /** The caption's middle, holding a Center's controls where they fit. */
    private final FrameLayout middle;
    private Center center;
    /** On a desktop monitor, with the caption's settings button not shown (a Mac's full screen). */
    private boolean settingsElsewhere;
    /** Where the caption's trailing buttons begin, from the last look at it; 0: not in it. */
    private int trailingEdge;
    private final View.OnLayoutChangeListener exclude = (v, l, t, r, b, ol, ot, or, ob) -> {
        if (Build.VERSION.SDK_INT >= 29)
            v.setSystemGestureExclusionRects(java.util.Collections.singletonList(new Rect(0, 0, r - l, b - t)));
    };
    /** Which way up: shows it, and turns it. */
    private ImageView turn;
    private boolean keyDown;  // Ctrl+Alt+R's down was taken, so its up is too

    /** Whether a device's picture turns with it held, so its orientation is chosen here. */
    /** The caption's own buttons' width, noted (captionRoom) for the next window's first shape. */
    private static final String CAPTION_BUTTONS = "caption-buttons";
    /** Their width until one is seen: Samsung DeX's (324 at 160 dpi), its app icon and menu, and minimise to close. */
    private static final int CAPTION_BUTTONS_DP = 330;

    /**
     * How wide a desktop window of device's must be for its controls to fit in the caption beside
     * the caption's own buttons (captionRoom), in pixels; 0 for one with no row to fit (the
     * Mac's settings go in its own bar). The caption's buttons are the window's where it says
     * (Android 15), else the last ones seen, else Samsung DeX's.
     */
    static int captionWidth(android.app.Activity a, android.view.WindowMetrics now, Device device) {
        if (!turns(device)) return 0;
        float dp = a.getResources().getDisplayMetrics().density;
        int own = 0;
        if (Build.VERSION.SDK_INT >= 35) {
            int width = now.getBounds().width();
            for (Rect r : now.getWindowInsets().getBoundingRects(WindowInsets.Type.captionBar()))
                own += r.width() < width ? r.width() : 0;
        }
        if (own <= 0) own = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(CAPTION_BUTTONS, 0);
        if (own <= 0) own = Math.round(CAPTION_BUTTONS_DP * dp);
        int buttons = 4;  // Home, App Switcher, orientation, settings (buildChoices)
        return own + Math.round((LEADING_GAP_DP + buttons * 36 + (buttons - 1) * 8 + LEADING_GAP_DP) * dp);
    }

    static boolean turns(Device device) {
        return device == Device.PHONE || device == Device.PAD;
    }

    /** The orientation chosen on desktop monitors (DesktopShape), Portrait unless one was. */
    static int orientation(Context c) {
        return orientation(c, Device.current(c));
    }

    /**
     * Which way up a device is held on a desktop, each its own; Portrait (as it stands) for one
     * whose picture does not turn.
     */
    static int orientation(Context c, Device device) {
        if (device == Device.MAC) {
            // The running display's way, whatever is chosen for the next start; the way chosen
            // until one runs.
            Boolean running = BootStats.macPanelPortrait(Kernel.cachedMacPanelSpec());
            boolean portrait = running != null ? running : macPortrait(c);
            return portrait ? DesktopShape.LANDSCAPE : DesktopShape.PORTRAIT;  // turned from its own
        }
        if (!turns(device)) return DesktopShape.PORTRAIT;
        synchronized (DesktopControls.class) {
            if (followedDevice == device && followed >= 0) return followed;
        }
        return chosen(c, device);
    }

    /** The Mac's display way up on desktop monitors (macPortrait): portrait or landscape. */
    private static final String MAC_DISPLAY = "mac-display";

    /**
     * Whether the Mac's display is portrait when it starts on a desktop monitor, as its window's
     * caption button chose (Device.macPanelGeometry; Settings' Mac display orientation is the
     * device's own screen's). macOS keeps the geometry it started with: a choice takes effect
     * when it starts again (chooseMac). Its window is shaped to the display running
     * (orientation), the Mac's landscape turned for a portrait one, with a size of its own.
     */
    static boolean macPortrait(Context c) {
        return "portrait".equals(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(MAC_DISPLAY, null));
    }

    /**
     * The way the device is held on desktop monitors, as iOS is told: the way chosen, which an
     * app turning the window (follow) does not change, but a screen holding it one way does.
     */
    static int held(Context c) {
        Device device = Device.current(c);
        return turns(device) ? chosen(c, device) : DesktopShape.PORTRAIT;
    }

    private static int chosen(Context c, Device device) {
        return DesktopShape.parse(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(orientationKey(device), null));
    }

    /**
     * The way the front app has turned the window to for the time being (DesktopShape.follow),
     * and for which device; -1 for none. For the process, not saved: the window is opened again
     * turned as a new activity, and a new start is the way chosen.
     */
    private static Device followedDevice;
    private static int followed = -1;
    /** What the screen in front allows (InterfaceOrientation.allowed), and for which device. */
    private static Device allowedDevice;
    private static int allowed = -1;

    /** The orientations the screen in front of device's allows now; -1: not known. */
    static synchronized void allowed(Device device, int mask) {
        allowedDevice = device;
        allowed = mask;
    }

    /** The way the screen in front holds device to (DesktopShape.heldTo); -1: none, or not known. */
    private static synchronized int heldTo(Device device) {
        return allowedDevice == device ? DesktopShape.heldTo(allowed) : -1;
    }

    private static synchronized boolean allowedKnown(Device device) {
        return allowedDevice == device && allowed > 0;
    }

    /**
     * iOS's interface is turned (InterfaceOrientation.turns) in a desktop window of device's:
     * true when the window is now to be turned another way. A screen that holds the device one
     * way (heldTo: a portrait-only Home Screen, a landscape-only game) makes that the way chosen,
     * as a phone turned for it stays turned: the next app opens that way up until another way is
     * chosen. An app turning its interface otherwise turns the window for as long as it does
     * (DesktopShape.follow), the way chosen not changed.
     */
    static synchronized boolean follow(Context c, Device device, int interfaceTurns) {
        if (!turns(device)) return false;
        int chosen = chosen(c, device), to = heldTo(device);
        int now = followedDevice == device ? followed : -1;
        int shapeBefore = now >= 0 ? now : chosen;
        if (to >= 0 && to != chosen) {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(orientationKey(device), DesktopShape.key(to)).apply();
            chosen = to;
            now = -1;  // the way the app turned it to is now the way chosen
        }
        int next = DesktopShape.follow(chosen, now, interfaceTurns);
        followedDevice = next >= 0 ? device : null;
        followed = next;
        return (next >= 0 ? next : chosen) != shapeBefore;
    }

    private static String orientationKey(Device device) {
        return ORIENTATION + "-" + device.name().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * `content` is the view the panel is in, moved down below the bar while it shows; `root` the
     * window's content frame holding it. `changed` runs when the orientation has been chosen.
     */
    DesktopControls(MainActivity activity, Device device, FrameLayout root, View content, Runnable changed) {
        this.activity = activity;
        this.turns = turns(device);
        this.device = device;
        this.content = content;
        this.changed = changed;
        ui = new Ui(activity);
        bar = new FrameLayout(activity);
        bar.setVisibility(View.GONE);
        bar.setBackgroundColor(0xff000000);
        middle = new FrameLayout(activity);
        bar.addView(middle, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        pill = new FrameLayout(activity);
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(0xEB0A0A0C);
        pillBg.setCornerRadius(ui.dp(18));
        pill.setBackground(pillBg);
        pill.setPadding(ui.dp(6), ui.dp(4), ui.dp(6), ui.dp(4));
        pill.setVisibility(View.GONE);
        drop = new LinearLayout(activity);
        drop.setVisibility(View.GONE);
        panelPrefs = activity.getSharedPreferences("panel", Context.MODE_PRIVATE);
        buildChoices();
        bar.setOnApplyWindowInsetsListener((v, insets) -> {
            place(insets);
            return insets;
        });
        root.addView(bar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP));
        root.addView(drop, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        applyEdge();
        panelPrefs.registerOnSharedPreferenceChangeListener(edgeChanged);
    }

    /** The activity is going: the setting is no longer followed. */
    void detach() {
        panelPrefs.unregisterOnSharedPreferenceChangeListener(edgeChanged);
    }

    /**
     * Hangs the handle from the edge chosen in Settings (MacControls.PREF_BAR_EDGE, the Mac's key
     * bar's as well): the top's middle, or the middle of the left or right side, where the
     * choices then stand in a column.
     */
    private void applyEdge() {
        String chosen = panelPrefs.getString(MacControls.PREF_BAR_EDGE, MacControls.EDGES[TOP]);
        edge = TOP;
        for (int i = 0; i < MacControls.EDGES.length; i++) if (MacControls.EDGES[i].equals(chosen)) edge = i;
        boolean side = edge != TOP;
        drop.removeAllViews();
        drop.setOrientation(side ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        drop.setGravity(side ? Gravity.CENTER_VERTICAL : Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams hl = side ? new LinearLayout.LayoutParams(ui.dp(16), ui.dp(56))
                : new LinearLayout.LayoutParams(ui.dp(56), ui.dp(16));
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        if (edge == TOP) pl.topMargin = ui.dp(4);
        else if (edge == LEFT) pl.leftMargin = ui.dp(4);
        else pl.rightMargin = ui.dp(4);
        if (edge == RIGHT) {
            drop.addView(pill, pl);
            drop.addView(handle(), hl);
        } else {
            drop.addView(handle(), hl);
            drop.addView(pill, pl);
        }
        FrameLayout.LayoutParams dl = (FrameLayout.LayoutParams) drop.getLayoutParams();
        if (dl != null) {
            dl.gravity = edge == TOP ? Gravity.TOP | Gravity.CENTER_HORIZONTAL
                    : (edge == LEFT ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL;
            drop.setLayoutParams(dl);
        }
        if (choices.getParent() == pill) stack(side);
        bar.requestApplyInsets();
    }

    /** The choices in a row (the caption's, the top's), or a column (a side's). */
    private void stack(boolean column) {
        choices.setOrientation(column ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        for (int i = 0; i < choices.getChildCount(); i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ui.dp(36),
                    column ? ui.dp(28) : ViewGroup.LayoutParams.MATCH_PARENT);
            if (i > 0) {
                if (column) lp.topMargin = ui.dp(8);
                else lp.leftMargin = ui.dp(8);
            }
            choices.getChildAt(i).setLayoutParams(lp);
        }
        ViewGroup.LayoutParams cl = choices.getLayoutParams();
        if (cl != null) {
            int h = column ? ViewGroup.LayoutParams.WRAP_CONTENT : ui.dp(28);
            if (cl.height != h) {
                cl.height = h;
                choices.setLayoutParams(cl);
            }
        }
    }

    /**
     * The pull-down handle: a notch hanging from the top edge, as the Mac's key bar has (MacControls).
     * A click, or a pull down, shows the choices; a click hides them.
     */
    private View handle() {
        boolean side = edge != TOP;
        int hug = edge == LEFT ? Gravity.LEFT : edge == RIGHT ? Gravity.RIGHT : Gravity.TOP;
        FrameLayout zone = new FrameLayout(activity);  // larger than the notch, to be easy to hit
        View notch = new View(activity);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF000000);
        float r = ui.dp(6);
        // Rounded on the side away from the edge it hangs from.
        bg.setCornerRadii(edge == LEFT ? new float[] {0, 0, r, r, r, r, 0, 0}
                : edge == RIGHT ? new float[] {r, r, 0, 0, 0, 0, r, r}
                : new float[] {0, 0, 0, 0, r, r, r, r});
        notch.setBackground(bg);
        zone.addView(notch, new FrameLayout.LayoutParams(side ? ui.dp(8) : ui.dp(56), side ? ui.dp(56) : ui.dp(8),
                hug | (side ? Gravity.CENTER_VERTICAL : Gravity.CENTER_HORIZONTAL)));
        View grabber = new View(activity);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0x66FFFFFF);
        g.setCornerRadius(ui.dp(1));
        grabber.setBackground(g);
        FrameLayout.LayoutParams gl = new FrameLayout.LayoutParams(side ? ui.dp(2) : ui.dp(22),
                side ? ui.dp(22) : ui.dp(2), hug | (side ? Gravity.CENTER_VERTICAL : Gravity.CENTER_HORIZONTAL));
        if (edge == LEFT) gl.leftMargin = ui.dp(3);
        else if (edge == RIGHT) gl.rightMargin = ui.dp(3);
        else gl.topMargin = ui.dp(3);
        zone.addView(grabber, gl);
        String says = activity.getString(R.string.desktop_controls_handle);
        zone.setContentDescription(says);
        zone.setTooltipText(says);
        zone.setFocusable(false);
        zone.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;

            /** How far the pointer went away from the edge the handle hangs from. */
            private float inward(android.view.MotionEvent e) {
                return edge == LEFT ? e.getRawX() - downX : edge == RIGHT ? downX - e.getRawX() : e.getRawY() - downY;
            }

            @Override
            public boolean onTouch(View v, android.view.MotionEvent e) {
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        return true;
                    case android.view.MotionEvent.ACTION_MOVE:
                        if (!dropOpen && inward(e) >= ui.dp(12)) setDropOpen(true);
                        return true;
                    case android.view.MotionEvent.ACTION_UP:
                        if (Math.abs(inward(e)) < ui.dp(12)) setDropOpen(!dropOpen);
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

    /** The window was turned for the front app (follow): the orientation button shows it. */
    void followed() {
        if (turn != null) showChoice();
    }

    /** The window may have moved display, or become or stopped being a desktop one. */
    void windowChanged() {
        attached();
        bar.requestApplyInsets();
    }

    /** Controls to put in the caption's middle where they fit, in place of any before; null: none. */
    void setCenter(Center c) {
        if (center != null) {
            View v = center.view();
            if (v.getParent() == middle) {
                v.removeOnLayoutChangeListener(exclude);
                middle.removeView(v);
            }
            center.setOnResized(null);
            center.placed(false);
        }
        center = c;
        if (c != null) {
            c.setOnResized(bar::requestApplyInsets);
            c.settingsElsewhere(settingsElsewhere);
        }
        bar.requestApplyInsets();
    }

    /** The window's density changed (it moved display): the controls are sized afresh. */
    void densityChanged() {
        buildChoices();
        bar.requestApplyInsets();
    }

    /** Ctrl+Alt+R steps the orientation on a desktop monitor, before the key reaches iOS. */
    boolean key(KeyEvent e) {
        if (!turns || e.getKeyCode() != KeyEvent.KEYCODE_R) return false;
        if (e.getAction() == KeyEvent.ACTION_UP && keyDown) {
            keyDown = false;
            return true;
        }
        if (e.getAction() != KeyEvent.ACTION_DOWN || !e.isCtrlPressed() || !e.isAltPressed()
                || e.isMetaPressed() || e.isShiftPressed() || !DesktopWindow.onDesktop(activity)) return false;
        keyDown = true;
        if (e.getRepeatCount() == 0 && !held()) choose(DesktopShape.next(chosen(activity, device)), true);
        return true;
    }

    private void choose(int orientation, boolean say) {
        synchronized (DesktopControls.class) {
            followedDevice = null;  // a way chosen by hand is the way, whatever the app did
            followed = -1;
        }
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(orientationKey(device), DesktopShape.key(orientation)).apply();
        if (turn != null) showChoice();
        if (say) Toast.makeText(activity, activity.getString(R.string.desktop_orientation_now,
                activity.getString(LABELS[orientation])), Toast.LENGTH_SHORT).show();
        changed.run();
    }

    /**
     * The choices, sized for the display's density as it is now: built again when it changes, as
     * moving between the phone's screen and a desktop monitor does without a new activity.
     */
    private void buildChoices() {
        if (choices != null && choices.getParent() != null) ((ViewGroup) choices.getParent()).removeView(choices);
        choices = new LinearLayout(activity);
        choices.setOrientation(LinearLayout.HORIZONTAL);
        turn = null;
        if (turns) {
            // iOS's gestures from the bottom edge, which a mouse makes badly (a press dragged
            // from the very edge, where a desktop window resizes): Home, and the app switcher.
            say(control(R.drawable.nav_home, v -> activity.iosHome()), R.string.desktop_home);
            say(control(R.drawable.ic_tray_switcher, v -> activity.iosAppSwitcher()), R.string.nav_switcher);
            turn = control(0, v -> {
                if (!held()) choose(DesktopShape.next(chosen(activity, device)), false);
            });
        } else if (device == Device.MAC) {
            turn = control(0, v -> chooseMac(!macPortrait(activity)));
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
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(28), Gravity.CENTER));
        if (turn != null) showChoice();
    }

    /**
     * The Mac's display chosen portrait or landscape on desktop monitors. macOS sets its
     * display's geometry as it starts, so one running another way is offered a restart now (as
     * Settings offers for its geometry); otherwise the choice waits for its next start. The
     * window is shaped to it when it has started (MainActivity, DesktopWindow.turned).
     */
    private void chooseMac(boolean portrait) {
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(MAC_DISPLAY, portrait ? "portrait" : "landscape").apply();
        showChoice();
        String running = Kernel.runningMacPanelSpec();
        Context app = activity.getApplicationContext();
        String next = Kernel.effectiveMacPanelSpec(app);
        Boolean runningPortrait = BootStats.macPanelPortrait(running), nextPortrait = BootStats.macPanelPortrait(next);
        if (running == null || runningPortrait == null || runningPortrait.equals(nextPortrait)) return;
        String way = activity.getString(LABELS[portrait ? DesktopShape.PORTRAIT : DesktopShape.LANDSCAPE]);
        Dialogs.danger(Dialogs.builder(activity)
                .setTitle(activity.getString(R.string.desktop_mac_restart_title, way))
                .setMessage(R.string.desktop_mac_restart_body)
                .setNegativeButton(R.string.desktop_mac_restart_later, null)
                .setPositiveButton(R.string.desktop_mac_restart_now, (d, w) -> new Thread(() -> {
                    Kernel.restartMac(app);
                    activity.runOnUiThread(() -> {
                        if (!activity.isFinishing() && !activity.isDestroyed())
                            activity.startActivity(new android.content.Intent(activity, MainActivity.class)
                                    .setAction(MainActivity.ACTION_MAC_RESTARTED)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP));
                    });
                }, "restart-mac").start())
                .show());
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
        b.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));
        b.setColorFilter(ui.textPrimary);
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
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ui.dp(36), ViewGroup.LayoutParams.MATCH_PARENT);
        if (choices.getChildCount() > 0) lp.leftMargin = ui.dp(8);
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

    private GradientDrawable track() {
        GradientDrawable track = new GradientDrawable();
        track.setColor(activity.getColor(R.color.quick_tile_top));
        track.setCornerRadius(ui.dp(14));
        return track;
    }

    /** The orientation button shows the way the device is held, and says what a click does. */
    /**
     * The screen in front holds the device one way (an app allowing only portrait or only
     * landscape, an iPhone's Home Screen), as SpringBoard says: the button shows that way,
     * greyed, and turns nothing until it lets go. Where SpringBoard has not said, an app holding
     * the window the other way from the one chosen (DesktopShape.follow) is taken for one.
     */
    private boolean held() {
        if (allowedKnown(device)) return heldTo(device) >= 0;
        return orientation(activity, device) != chosen(activity, device);
    }

    /** The way chosen, which the button turns on from; or the way the screen holds it (held). */
    private void showChoice() {
        if (!turns) {  // the Mac's: its display's way chosen, never held by an app
            int now = macPortrait(activity) ? DesktopShape.PORTRAIT : DesktopShape.LANDSCAPE;
            int next = DesktopShape.next(now);
            turn.setImageResource(ICONS[now]);
            String says = activity.getString(R.string.desktop_orientation_turn,
                    activity.getString(LABELS[now]), activity.getString(LABELS[next]));
            turn.setContentDescription(says);
            turn.setTooltipText(says);
            return;
        }
        int now = chosen(activity, device), next = DesktopShape.next(now), shown = orientation(activity, device);
        boolean held = held();
        int to = heldTo(device);
        if (held && to >= 0) shown = to;
        turn.setImageResource(ICONS[shown]);
        turn.setAlpha(held ? 0.38f : 1f);
        String says = held
                ? activity.getString(R.string.desktop_orientation_held, activity.getString(LABELS[shown]))
                : activity.getString(R.string.desktop_orientation_turn,
                        activity.getString(LABELS[now]), activity.getString(LABELS[next]));
        turn.setContentDescription(says);
        turn.setTooltipText(says);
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
        // panel, which keeps the height; settings alone (the Mac's) go in the system's own bar
        // instead (MacControls).
        int height = caption;
        boolean floating = show && !inCaption && turns;
        ViewGroup into = floating ? pill : bar;
        if (choices.getParent() != into) {
            if (choices.getParent() != null) ((ViewGroup) choices.getParent()).removeView(choices);
            into.addView(choices, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ui.dp(28), Gravity.CENTER));
            stack(floating && edge != TOP);
        }
        if (!floating && dropOpen) setDropOpen(false);
        drop.setVisibility(floating ? View.VISIBLE : View.GONE);
        if (floating) {
            FrameLayout.LayoutParams dl = (FrameLayout.LayoutParams) drop.getLayoutParams();
            int top = edge == TOP ? caption : 0;  // a side's handle is centred on the whole height
            if (dl.topMargin != top) {
                dl.topMargin = top;
                drop.setLayoutParams(dl);
            }
        }
        choices.setVisibility(show && (inCaption || turns) ? View.VISIBLE : View.GONE);
        if (!floating) {
            FrameLayout.LayoutParams cp = (FrameLayout.LayoutParams) choices.getLayoutParams();
            int gravity = Gravity.START | Gravity.CENTER_VERTICAL;
            int margin = inCaption ? leading + ui.dp(LEADING_GAP_DP) : 0;
            if (cp.gravity != gravity || cp.leftMargin != margin) {
                cp.gravity = gravity;
                cp.leftMargin = margin;
                choices.setLayoutParams(cp);
            }
        }
        placeCenter(inCaption ? leading : -1);
        boolean was = settingsElsewhere;
        settingsElsewhere = show && !inCaption && !turns;
        if (was != settingsElsewhere && center != null) center.settingsElsewhere(settingsElsewhere);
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
    }

    /**
     * Puts the Center's controls in the middle of the caption when they fit between our choices
     * (after the leading buttons, which end at `leading`; -1: not in the caption) and the
     * trailing buttons, and takes them out of it when they do not.
     */
    private void placeCenter(int leading) {
        if (center == null) return;
        View keys = center.view();
        boolean fits = false;
        if (leading >= 0 && trailingEdge > 0) {
            int width = activity.getWindowManager().getCurrentWindowMetrics().getBounds().width();
            keys.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            int gap = ui.dp(LEADING_GAP_DP), w = keys.getMeasuredWidth(), from = (width - w) / 2;
            fits = w > 0 && from >= leading + gap + rowWidth() + gap && from + w <= trailingEdge - gap;
        }
        ViewGroup parent = (ViewGroup) keys.getParent();
        if (fits && parent != middle) {
            if (parent != null) parent.removeView(keys);
            center.placed(true);
            middle.addView(keys, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ui.dp(28), Gravity.CENTER));
            keys.addOnLayoutChangeListener(exclude);
        } else if (!fits && parent == middle) {
            keys.removeOnLayoutChangeListener(exclude);
            middle.removeView(keys);
            center.placed(false);
        }
    }

    /**
     * Where the caption's leading buttons (DeX: the app's icon and its menu chevron) end, where
     * the choice fits between them and the trailing ones (minimise to close); -1 where it does
     * not. The clusters are told by the edge they hug, not the
     * half they start in: in a narrow window the trailing one starts left of the middle.
     */
    /**
     * The choices' width as the caption's row (stack's sizes), not as they stand: a side's handle
     * holds them in a column, one button wide.
     */
    private int rowWidth() {
        int shown = 0;
        for (int i = 0; i < choices.getChildCount(); i++)
            if (choices.getChildAt(i).getVisibility() != View.GONE) shown++;
        return shown == 0 ? 0 : shown * ui.dp(36) + (shown - 1) * ui.dp(8);
    }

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
        trailingEdge = trailing;
        int own = leading + width - trailing;  // the caption's own buttons, for a window's first shape
        if (own > 0 && own != activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(CAPTION_BUTTONS, 0))
            activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(CAPTION_BUTTONS, own).apply();
        // The window stays draggable by the caption's free parts, which the gap is not the only one
        // of: DeX keeps room unused beside its own buttons in the trailing cluster.
        int need = ui.dp(LEADING_GAP_DP) + rowWidth();
        return trailing - leading >= need ? leading : -1;
    }
}
