// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Toast;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Foreground-only root gesture capture, with a configurable volume-key recovery shortcut. */
final class GestureBlocker {
    static final String ENABLED = "block-android-gestures";
    static final String SHORTCUT = "android-gesture-shortcut";
    static final String COUNT = "android-gesture-press-count";
    private static final CopyOnWriteArraySet<GestureBlocker> live = new CopyOnWriteArraySet<>();
    // A shortcut pauses capture for this app process; it never removes the user's opt-in.
    // Keep this across activity recreation so the same keys can always capture again.
    private static boolean restored;
    // Focus changes can restart capture repeatedly. Announce only a new user request or
    // this process's first successful capture, including across activity recreation.
    private static boolean announceBlocked = true;

    private final Activity activity;
    private final SharedPreferences prefs;
    private final Runnable changed;
    private final Consumer<MotionEvent> touch;
    private final BiConsumer<Integer, Long> unavailable;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final GestureToggleKeys keys = new GestureToggleKeys();
    private final SharedPreferences.OnSharedPreferenceChangeListener preferences = (p, key) -> {
        if (ENABLED.equals(key) || SHORTCUT.equals(key) || COUNT.equals(key)) main.post(() -> {
            keys.cancel();
            reconcile();
        });
    };
    private boolean focused, stopped, blocked, launching;
    private int generation, nextSession, requested;
    private Helper helper;
    private Runnable startupTimeout;
    private Toast toast;

    GestureBlocker(Activity activity, Runnable changed, Consumer<MotionEvent> touch,
            BiConsumer<Integer, Long> unavailable) {
        this.activity = activity;
        this.changed = changed;
        this.touch = touch;
        this.unavailable = unavailable;
        prefs = prefs(activity);
        prefs.registerOnSharedPreferenceChangeListener(preferences);
        live.add(this);
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) { return prefs(c).getBoolean(ENABLED, false); }

    static int shortcut(Context c) {
        return GestureToggleKeys.mode(prefs(c).getInt(SHORTCUT, GestureToggleKeys.DOWN));
    }

    static int count(Context c) {
        return GestureToggleKeys.clampCount(shortcut(c), prefs(c).getInt(COUNT, GestureToggleKeys.DEFAULT_COUNT));
    }

    static void setShortcut(Context c, int mode) {
        if (mode != GestureToggleKeys.UP && mode != GestureToggleKeys.DOWN) return;
        prefs(c).edit().putInt(SHORTCUT, mode).putInt(COUNT,
                GestureToggleKeys.clampCount(mode, count(c))).apply();
    }

    /** An explicit change in Settings arms/disarms the shortcut and resets a temporary restore. */
    static void setEnabled(Context c, boolean on) {
        if (on && !HostPrivilege.hasSuBinary()) {
            Toast.makeText(c, R.string.android_gestures_root_required, Toast.LENGTH_LONG).show();
            return;
        }
        restored = false;
        announceBlocked = on;
        prefs(c).edit().putBoolean(ENABLED, on).apply();
        for (GestureBlocker g : live) {
            g.keys.cancel();
            g.reconcile();
        }
    }

    static boolean blocking() {
        for (GestureBlocker g : live) if (g.blocked) return true;
        return false;
    }

    boolean isBlocked() { return blocked; }

    /** Only the Activity's real DOWN can authorize a monitor copy, and only at a system edge. */
    @SuppressWarnings("deprecation")
    boolean windowDown(MotionEvent event) {
        Helper h = helper;
        if (Build.VERSION.SDK_INT < 29 || !blocked || h == null || !wanted()
                || event.getActionMasked() != MotionEvent.ACTION_DOWN) return false;
        View decor = activity.getWindow().getDecorView();
        WindowInsets insets = decor.getRootWindowInsets();
        if (insets == null || decor.getWidth() <= 0 || decor.getHeight() <= 0) return false;
        Insets gestures = insets.getSystemGestureInsets();
        Insets mandatory = insets.getMandatorySystemGestureInsets();
        int[] location = new int[2];
        decor.getLocationOnScreen(location);
        GestureBlockProtocol.Region region = new GestureBlockProtocol.Region(
                location[0], location[1], location[0] + decor.getWidth(), location[1] + decor.getHeight(),
                Math.max(insets.getStableInsetLeft(), Math.max(gestures.left, mandatory.left)),
                Math.max(insets.getStableInsetTop(), Math.max(gestures.top, mandatory.top)),
                Math.max(insets.getStableInsetRight(), Math.max(gestures.right, mandatory.right)),
                Math.max(insets.getStableInsetBottom(), Math.max(gestures.bottom, mandatory.bottom)));
        if (!region.containsEdge(event.getRawX(), event.getRawY())) return false;
        if (!h.claim(new GestureBlockProtocol.Claim(requested, event.getDeviceId(), event.getDownTime(), region))) {
            fail(h);
            return false;
        }
        return true;
    }

    void volumeKey(KeyEvent e) {
        if (!focused || stopped || !enabled(activity)
                || (e.getAction() != KeyEvent.ACTION_DOWN && e.getAction() != KeyEvent.ACTION_UP)) return;
        keys.configure(shortcut(activity), count(activity));
        int remaining = keys.handle(e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP,
                e.getAction() == KeyEvent.ACTION_DOWN, e.getRepeatCount() != 0, e.isCanceled(), e.getEventTime());
        if (remaining < 0) return;
        boolean restore = !restored;
        if (remaining > 0) {
            show(activity.getString(restore ? R.string.android_gestures_restore_progress
                    : R.string.android_gestures_block_progress, remaining));
        } else {
            restored = restore;
            announceBlocked = !restore;
            for (GestureBlocker g : live) {
                g.keys.cancel();
                g.reconcile();
            }
            show(activity.getString(restore ? R.string.android_gestures_restored : R.string.android_gestures_blocking));
        }
    }

    void focus(boolean focused) {
        if (this.focused != focused) keys.cancel();
        this.focused = focused;
        if (!focused) cancelToast();
        reconcile();
    }

    private boolean wanted() { return !stopped && focused && enabled(activity) && !restored; }

    private void reconcile() {
        if (!wanted()) {
            closeHelper();
            return;
        }
        if (activity instanceof MainActivity) ((MainActivity) activity).unpinIfPinned();
        if (helper == null) {
            if (!launching) start();
        } else if (helper.ready && requested == 0) {
            requested = ++nextSession;
            if (!helper.send(requested)) fail(helper);
        }
    }

    private void setBlocked(boolean block) {
        if (blocked == block) return;
        blocked = block;
        changed.run();
    }

    private void show(String text) {
        if (toast != null) toast.cancel();
        toast = Toast.makeText(activity, text, Toast.LENGTH_SHORT);
        toast.show();
    }

    private void cancelToast() {
        if (toast != null) { toast.cancel(); toast = null; }
    }

    private void applied(Helper h, int session) {
        if (helper != h || requested != session || !wanted()) return;
        setBlocked(session > 0);
        if (blocked && announceBlocked) {
            announceBlocked = false;
            show(activity.getString(R.string.android_gestures_blocked));
        }
    }

    private void start() {
        launching = true;
        int mine = ++generation;
        int display = ExternalDisplay.activityDisplayId(activity);
        // APK paths can contain shell metacharacters: quote the entire value for su -c.
        String apk = activity.getApplicationInfo().sourceDir.replace("'", "'\\''");
        String command = "CLASSPATH='" + apk + "' /system/bin/app_process /system/bin "
                + "--nice-name=idroid-gestures dev.idroid.panel.GestureBlockServer "
                + (Process.myUid() / 100000) + " " + display;
        new Thread(() -> {
            Helper started = null;
            try { started = new Helper(new ProcessBuilder("su", "-c", command).start()); }
            catch (IOException e) { Log.w("iDroid", "Cannot start root gesture capture", e); }
            Helper h = started;
            main.post(() -> {
                if (mine != generation || !wanted()) {
                    if (h != null) h.close();
                    return;
                }
                launching = false;
                if (h == null) { fail(null); return; }
                helper = h;
                new Thread(() -> read(h), "idroid-gestures").start();
                new Thread(() -> drainErrors(h), "idroid-gestures-log").start();
                heartbeat.run();
                if (helper != h) return;
                startupTimeout = () -> {
                    if (helper == h && !h.ready) fail(h);
                };
                main.postDelayed(startupTimeout, 30000);
            });
        }, "idroid-gestures-start").start();
    }

    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            Helper h = helper;
            if (h == null) return;
            if (!h.send(GestureBlockProtocol.HEARTBEAT)) { fail(h); return; }
            main.postDelayed(this, 1000);
        }
    };

    private void read(Helper h) {
        try (DataInputStream in = new DataInputStream(h.process.getInputStream())) {
            if (in.readInt() != GestureBlockProtocol.READY) throw new IOException("Gesture helper not ready");
            main.post(() -> {
                if (helper != h) return;
                h.ready = true;
                clearStartupTimeout();
                reconcile();
            });
            while (true) {
                int type = in.readInt(), session = in.readInt();
                if (type == GestureBlockProtocol.APPLIED) {
                    main.post(() -> applied(h, session));
                } else if (type == GestureBlockProtocol.UNCAPTURED) {
                    int deviceId = in.readInt();
                    long downTime = in.readLong();
                    main.post(() -> {
                        if (helper == h && blocked && requested == session && wanted())
                            unavailable.accept(deviceId, downTime);
                    });
                } else if (type == GestureBlockProtocol.MOTION) {
                    byte[] bytes = GestureBlockProtocol.readEvent(in);
                    Parcel parcel = Parcel.obtain();
                    MotionEvent event;
                    try {
                        parcel.unmarshall(bytes, 0, bytes.length);
                        parcel.setDataPosition(0);
                        event = MotionEvent.CREATOR.createFromParcel(parcel);
                    } finally {
                        parcel.recycle();
                    }
                    main.post(() -> {
                        try {
                            if (helper == h && blocked && requested == session && wanted()) touch.accept(event);
                        } finally { event.recycle(); }
                    });
                } else {
                    throw new IOException("Invalid gesture helper response");
                }
            }
        } catch (IOException | RuntimeException e) {
            if (!h.closed) Log.w("iDroid", "Root gesture capture ended", e);
        } finally {
            h.close();
            main.post(() -> { if (helper == h) fail(h); });
        }
    }

    private static void drainErrors(Helper h) {
        try (InputStream in = h.process.getErrorStream()) {
            byte[] buffer = new byte[1024];
            for (int n; (n = in.read(buffer)) >= 0; ) {
                if (n > 0) Log.w("iDroid", new String(buffer, 0, n, java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) { }
    }

    private void fail(Helper h) {
        if (helper != h) return;
        closeHelper();
        restored = false;
        keys.cancel();
        prefs.edit().putBoolean(ENABLED, false).apply();
        show(activity.getString(R.string.android_gestures_failed));
    }

    private void closeHelper() {
        ++generation;
        launching = false;
        main.removeCallbacks(heartbeat);
        clearStartupTimeout();
        requested = 0;
        if (helper != null) { helper.close(); helper = null; }
        setBlocked(false);
    }

    private void clearStartupTimeout() {
        if (startupTimeout != null) main.removeCallbacks(startupTimeout);
        startupTimeout = null;
    }

    void stop() {
        stopped = true;
        keys.cancel();
        prefs.unregisterOnSharedPreferenceChangeListener(preferences);
        live.remove(this);
        closeHelper();
        cancelToast();
    }

    private static final class Helper {
        final java.lang.Process process;
        final DataOutputStream out;
        boolean ready;
        volatile boolean closed;

        Helper(java.lang.Process process) {
            this.process = process;
            out = new DataOutputStream(process.getOutputStream());
        }

        synchronized boolean send(int session) {
            if (closed) return false;
            try { out.writeInt(session); out.flush(); return true; }
            catch (IOException e) { return false; }
        }

        synchronized boolean claim(GestureBlockProtocol.Claim claim) {
            if (closed) return false;
            try { GestureBlockProtocol.writeClaim(out, claim); out.flush(); return true; }
            catch (IOException e) { return false; }
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            try { out.close(); } catch (IOException ignored) { }
            process.destroy();
        }
    }
}
