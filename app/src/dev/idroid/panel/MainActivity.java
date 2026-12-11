// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * The iPhone that runs on this device: boots it (Kernel) and shows its screen, on the whole
 * of this one's, with its sound. The Android volume keys are the phone's volume keys; there
 * is no side button (iOS is set not to lock: tools/fwprep/data.go).
 */
public final class MainActivity extends Activity {
    /** Both volume keys held this long: out of iOS, and Android's home gets the screen back. */
    private static final long EXIT_HOLD_MS = 1500;

    private PanelLink link;
    private AudioLink sound;
    private PanelView panel;
    private HomeReady homeReady;
    private long volumeUpAt, volumeDownAt;  // when each was pressed, 0 unless it is down
    private boolean exiting;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Setup.needed(this)) {  // a device not set up yet: the guide first
            startActivity(new android.content.Intent(this, SetupActivity.class));
            finish();
            return;
        }
        HomeRole.sync(this);  // a role given before an update: the alias offers again
        BatteryLink.start(this);  // the phone's battery, for the iOS running here
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // The whole screen, under the system bars (hidden, onWindowFocusChanged) and around
        // a camera cutout, as the phone's own panel goes around its.
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
        if (android.os.Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        panel = new PanelView(this);
        link = new PanelLink(panel);
        panel.setLink(link);
        homeReady = new HomeReady(this, panel);
        setContentView(panel);
        if (android.os.Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (android.os.Build.VERSION.SDK_INT >= 33) takeBack();
        if (savedInstanceState == null) Installer.handle(this, getIntent());  // IPA files (InstallActivity)
        UpdateCheck.onLaunch(this);  // a newer release on GitHub: offered in a dialog
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        Installer.handle(this, intent);
    }

    /** A completed back with no left-edge gesture takes iOS Home, or leaves an empty panel. */
    private void backWithoutGesture() {
        if (panel.showsIos()) {
            link.key(PanelLink.USAGE_HOME, true);
            link.key(PanelLink.USAGE_HOME, false);
        } else {
            moveTaskToBack(true);
        }
    }

    /**
     * A back before Android 14, which says nothing of its gesture: the panel saw where the touch
     * that became it came down (PanelView.takenEdge). From the right edge it is Home, as on
     * Android 14; from the left edge it is nothing on iOS, as before (the middle of that edge is
     * iOS's own, PanelView.updateGestureExclusion). With no such touch it is the button's, so
     * Home, where Android has a back button: where it navigates by gestures, or does not say how,
     * the gesture was one the panel did not see (begun over a system bar, say) and its edge is
     * not known, so nothing is done rather than a Home that a swipe from the left did not ask for.
     */
    private void backUnseen() {
        if (!panel.showsIos()) {
            moveTaskToBack(true);
            return;
        }
        int edge = panel.takenEdge();
        if (edge == PanelView.EDGE_RIGHT || (edge == PanelView.EDGE_NONE && hasBackButton())) backWithoutGesture();
    }

    /**
     * Whether Android is known to have a back button. Before Android 10 it always has. From
     * then on the system's own setting says (config_navBarInteractionMode: 2 is gestures, no
     * button), read through this activity's resources: the navigation mode is an overlay of the
     * framework's, which Resources.getSystem() does not have applied. A system that does not
     * say is not known to have one.
     */
    private boolean hasBackButton() {
        if (Build.VERSION.SDK_INT < 29) return true;
        int id = getResources().getIdentifier("config_navBarInteractionMode", "integer", "android");
        return id != 0 && getResources().getInteger(id) != 2;
    }

    /**
     * Android's back gesture from the left edge is iOS's, as it happens: the system tells how
     * the finger moves from the moment it takes the gesture, and the panel's finger moves with
     * it (PanelView.backStart). One from the right edge (iOS has none there) and a back with
     * no gesture (the button: onBackInvoked alone, or from Android 16 a gesture of no edge) go
     * through backWithoutGesture: Home, or with no iOS on the panel, out of the app.
     */
    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;  // a gesture under way, which iOS takes
                    private boolean fromLeft;   // a gesture under way from the left edge, taken or not

                    @Override
                    public void onBackStarted(BackEvent e) {
                        // The left edge alone is iOS's: from the right, and from no edge (the
                        // button's, as Android 16 tells it), a back ends in backWithoutGesture.
                        fromLeft = e.getSwipeEdge() == BackEvent.EDGE_LEFT;
                        following = fromLeft && panel.backStart(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (following) panel.backMove(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following) panel.backEnd(false);
                        following = fromLeft = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following, wasFromLeft = fromLeft;
                        following = fromLeft = false;
                        if (wasFollowing) panel.backEnd(true);
                        // One from the left that iOS did not take is no Home either.
                        else if (!wasFromLeft || !panel.showsIos()) backWithoutGesture();
                    }
                });
    }

    /** Android 13: back is a callback, with nothing of the gesture before its end. */
    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backUnseen);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        // Before Android 13 back is a key (from 13 on, onCreate's callback has it), with nothing
        // of the gesture before its end.
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backUnseen();
            return true;
        }
        int usage;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP: usage = PanelLink.USAGE_VOLUME_UP; break;
            case KeyEvent.KEYCODE_VOLUME_DOWN: usage = PanelLink.USAGE_VOLUME_DOWN; break;
            default: return super.dispatchKeyEvent(e);
        }
        trackExit(e);
        if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
            link.key(usage, e.getAction() == KeyEvent.ACTION_DOWN);
        return true;
    }

    /**
     * The way out, since iDroid is the home app and a home press is iOS: both volume keys held
     * (each key's repeats keep this going), which leaves the single key to iOS's volume, as the
     * phone's is (VolumeLink). Then Android's home gets the screen back.
     */
    private void trackExit(KeyEvent e) {
        long now = SystemClock.uptimeMillis();
        boolean up = e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP;
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            if (e.getRepeatCount() == 0) {
                if (up) volumeUpAt = now;
                else volumeDownAt = now;
            } else checkExit(now);
        } else if (e.getAction() == KeyEvent.ACTION_UP) {
            if (up) volumeUpAt = 0;
            else volumeDownAt = 0;
        }
    }

    private void checkExit(long now) {
        if (exiting || volumeUpAt == 0 || volumeDownAt == 0) return;
        if (now - volumeUpAt < EXIT_HOLD_MS || now - volumeDownAt < EXIT_HOLD_MS) return;
        exiting = true;
        final boolean home = HomeRole.isDefault(this);
        panel.setStatus(getString(R.string.status_leaving), null);
        new Thread(() -> {
            Kernel.shutdown();
            runOnUiThread(() -> {
                if (home) {
                    // The role is given back on the system's page (there is no other home app
                    // to fall back to before it is chosen): withdraw the alias, then ask.
                    HomeRole.offer(this, false);
                    try {
                        startActivity(HomeRole.request(this));
                    } catch (android.content.ActivityNotFoundException ignored) {
                    }
                }
                finishAndRemoveTask();
            });
        }, "exit").start();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) return;
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {  // (it looks for a running system over the network first)
            boolean first = Setup.firstBoot(app);  // before the boot: it makes what tells
            Kernel.State state = Kernel.boot(app);
            homeReady.start();  // after the boot: a new one has removed what the last said
            if (state == Kernel.State.FAILED)
                panel.setStatus(app.getString(R.string.status_failed), app.getString(R.string.status_failed_detail));
            else if (first)
                panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
        }, "boot").start();
        link.start();
        sound = new AudioLink();
        sound.start();
    }

    @Override
    protected void onStop() {
        sound.stop();
        link.stop();
        homeReady.stop();
        link = new PanelLink(panel);
        panel.setLink(link);
        super.onStop();
    }
}
