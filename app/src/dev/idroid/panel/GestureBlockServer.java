// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.annotation.SuppressLint;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.system.Os;
import android.view.InputEvent;
import android.view.InputEventReceiver;
import android.view.InputMonitor;
import android.view.MotionEvent;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

/**
 * Opt-in UID-0 input monitor. AOSP InputManager.monitorGestureInput / InputMonitor.pilferPointers
 * observe the Android-calibrated touch stream and request ownership from other recognizers.
 * IStatusBarService disableForUser/disable2ForUser use this process's own death-tracked Binder
 * token; neither global settings nor another caller's restrictions are changed.
 *
 * API origins: frameworks/base core/java/android/{hardware/input/InputManager,view/InputMonitor,
 * app/StatusBarManager}.java and core/java/com/android/internal/statusbar/IStatusBarService.aidl.
 * See docs/android-gesture-blocking.md for the Google sources and lifecycle contract.
 */
@SuppressLint({"PrivateApi", "NewApi", "BlockedPrivateApi", "DiscouragedPrivateApi"})
public final class GestureBlockServer {
    private final DataOutputStream out = new DataOutputStream(System.out);
    private final IBinder token = new Binder();
    private final Object statusBar;
    private final Method disable, disable2;
    private final int flags, flags2, userId, displayId;
    private InputMonitor monitor;
    private InputEventReceiver receiver;
    private CaptureGate capture;
    private int session;
    private volatile long heartbeat = SystemClock.uptimeMillis();
    private volatile long operationSince;

    private GestureBlockServer(int userId, int displayId) throws Exception {
        this.userId = userId;
        this.displayId = displayId;
        Class<?> stub = Class.forName("com.android.internal.statusbar.IStatusBarService$Stub");
        IBinder service = ServiceManager.getService("statusbar");
        if (service == null) throw new IOException("Status bar service unavailable");
        statusBar = stub.getMethod("asInterface", IBinder.class).invoke(null, service);
        Class<?> api = Class.forName("com.android.internal.statusbar.IStatusBarService");
        disable = api.getMethod("disableForUser", int.class, IBinder.class, String.class, int.class);
        disable2 = api.getMethod("disable2ForUser", int.class, IBinder.class, String.class, int.class);
        // Pilfering races other gesture recognizers, especially on rapid successive swipes.
        // Keep Home/Recents disabled as well. ROMs may redirect that stream to the window;
        // GestureTouchStream merges it with the monitor instead of losing the guest gesture.
        flags = flags("DISABLE_EXPAND", "DISABLE_HOME", "DISABLE_RECENT", "DISABLE_BACK", "DISABLE_SEARCH",
                "DISABLE_NOTIFICATION_ICONS", "DISABLE_SYSTEM_INFO", "DISABLE_CLOCK");
        flags2 = flags("DISABLE2_QUICK_SETTINGS", "DISABLE2_NOTIFICATION_SHADE", "DISABLE2_SYSTEM_ICONS");
    }

    private static int flags(String... names) throws Exception {
        Class<?> manager = Class.forName("android.app.StatusBarManager");
        int result = 0;
        for (String name : names) result |= manager.getField(name).getInt(null);
        return result;
    }

    private void restrict(boolean block) throws Exception {
        disable.invoke(statusBar, block ? flags : 0, token, "dev.idroid.panel", userId);
        disable2.invoke(statusBar, block ? flags2 : 0, token, "dev.idroid.panel", userId);
    }

    private void setSession(int next) throws Exception {
        closeMonitor();
        session = 0;
        if (next > 0) {
            Object input;
            try {
                input = Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null);
            } catch (ClassNotFoundException e) {
                input = Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null);
            }
            monitor = (InputMonitor) input.getClass().getMethod("monitorGestureInput", String.class, int.class)
                    .invoke(input, "iDroid gestures", displayId);
            capture = new CaptureGate(next);
            receiver = new InputEventReceiver(monitor.getInputChannel(), Looper.myLooper()) {
                @Override public void onInputEvent(InputEvent event) {
                    boolean handled = false;
                    operationSince = SystemClock.uptimeMillis();
                    try {
                        if (event instanceof MotionEvent) {
                            handled = capture.motion((MotionEvent) event);
                        }
                    } catch (Exception e) {
                        e.printStackTrace(System.err);
                        System.exit(1);  // process death releases the input monitor and status bar token
                    } finally {
                        try { finishInputEvent(event, handled); }
                        finally { operationSince = 0; }
                    }
                }
            };
            restrict(true);
            session = next;
        } else {
            restrict(false);
        }
        out.writeInt(GestureBlockProtocol.APPLIED);
        out.writeInt(session);
        out.flush();
    }

    private void closeMonitor() {
        if (receiver != null) { receiver.dispose(); receiver = null; }
        if (monitor != null) { monitor.dispose(); monitor = null; }
        if (capture != null) { capture.clear(); capture = null; }
    }

    private void claim(GestureBlockProtocol.Claim claim) throws IOException {
        if (capture != null && claim.session == session) capture.claim(claim);
    }

    /** A spy copy is never evidence that a touch belongs to this app's window. */
    private final class CaptureGate {
        private static final int MAX_GESTURES = 32, MAX_SAMPLES = 256;
        private final int owner;
        private final ArrayDeque<PendingGesture> pending = new ArrayDeque<>();
        private final LinkedHashMap<Integer, Long> latest = new LinkedHashMap<>();
        private final LinkedHashMap<Integer, Long> touching = new LinkedHashMap<>();
        private int samples;
        private boolean untrackedTouch;

        CaptureGate(int owner) { this.owner = owner; }

        private PendingGesture find(int deviceId, long downTime) {
            for (PendingGesture gesture : pending) {
                if (gesture.deviceId == deviceId && gesture.downTime == downTime) return gesture;
            }
            return null;
        }

        private PendingGesture add(int deviceId, long downTime) throws IOException {
            while (pending.size() >= MAX_GESTURES) {
                PendingGesture old = evictable(false);
                if (old == null) { unavailable(deviceId, downTime); return null; }
                discard(old, true);
            }
            PendingGesture gesture = new PendingGesture(deviceId, downTime);
            pending.addLast(gesture);
            return gesture;
        }

        private PendingGesture evictable(boolean withSamples) {
            for (PendingGesture gesture : pending) {
                // Once ownership is granted, preserve its terminal event even if
                // another device floods the monitor or the command pipe.
                if (!gesture.authorized && (!withSamples || !gesture.events.isEmpty())) return gesture;
            }
            return null;
        }

        private void track(MotionEvent event) {
            int action = event.getActionMasked(), device = event.getDeviceId();
            long began = event.getDownTime();
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                Long active = touching.get(device);
                if (active != null && active == began) touching.remove(device);
            } else if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE
                    || action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
                if (!touching.containsKey(device) && touching.size() >= MAX_GESTURES) {
                    // With more devices than we can track, pointer ownership cannot be
                    // proven. Keep normal delivery and suppress pilfering until restart.
                    untrackedTouch = true;
                } else { touching.put(device, began); }
            }
        }

        private boolean mayPilfer() {
            if (untrackedTouch) return false;
            // AOSP's pilfer call takes all devices currently touching the monitor,
            // including mouse sources. Buffered-event eviction must not erase this guard.
            for (Integer device : touching.keySet()) {
                PendingGesture gesture = find(device, touching.get(device));
                if (gesture == null || !gesture.authorized) return false;
            }
            return true;
        }

        void claim(GestureBlockProtocol.Claim claim) throws IOException {
            PendingGesture gesture = find(claim.deviceId, claim.downTime);
            if (gesture == null) {
                Long seen = latest.get(claim.deviceId);
                if (seen != null && claim.downTime <= seen) { unavailable(claim.deviceId, claim.downTime); return; }
                gesture = add(claim.deviceId, claim.downTime);
                if (gesture == null) return;
            }
            if (gesture.claim != null) return;
            gesture.claim = claim;
            if (gesture.down != null) {
                if (!claim.region.containsEdge(gesture.down.getRawX(), gesture.down.getRawY())) {
                    discard(gesture, true);
                    return;
                }
                gesture.authorized = true;
                // The pipe may lag behind physical input. Never pilfer in response to a
                // delayed command: Android's API cannot bind that request to a downTime.
                flush(gesture);
                if (gesture.ended) discard(gesture, false);
            }
        }

        boolean motion(MotionEvent event) throws IOException {
            track(event);
            if (!GestureBlockProtocol.capturesSource(event.getSource())) return false;
            int action = event.getActionMasked(), device = event.getDeviceId();
            long began = event.getDownTime();
            PendingGesture gesture = find(device, began);
            if (action == MotionEvent.ACTION_DOWN) {
                // A channel's next DOWN proves it cannot complete its older live gesture.
                for (PendingGesture old : pending.toArray(new PendingGesture[0])) {
                    if (old != gesture && old.deviceId == device && old.downTime < began
                            && (old.down == null || !old.ended))
                        discard(old, true);
                }
                Long seen = latest.get(device);
                if (seen != null && began <= seen) return false;
                latest.remove(device);
                latest.put(device, began);
                if (latest.size() > MAX_GESTURES) latest.remove(latest.keySet().iterator().next());
                if (gesture == null) gesture = add(device, began);
                if (gesture == null) return false;
                gesture.down = MotionEvent.obtain(event);
                if (gesture.claim != null) {
                    if (!gesture.claim.region.containsEdge(event.getRawX(), event.getRawY())) {
                        discard(gesture, true);
                        return false;
                    }
                    gesture.authorized = true;
                }
            }
            if (gesture == null || gesture.down == null || gesture.ended
                    || event.getSource() != gesture.down.getSource()) return false;
            gesture.ended = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
            if (gesture.authorized) {
                // A claim can arrive after DOWN. Only a live callback for that same
                // gesture can request ownership; replaying buffered samples cannot.
                if (!gesture.ended && !gesture.pilfered && mayPilfer()) {
                    gesture.pilfered = true;
                    monitor.pilferPointers();
                }
                send(event);
                if (gesture.ended) discard(gesture, false);
                return true;
            }
            MotionEvent last = gesture.events.peekLast();
            if (action == MotionEvent.ACTION_MOVE && last != null
                    && last.getActionMasked() == action && last.getPointerCount() == event.getPointerCount()) {
                gesture.events.removeLast().recycle();
                samples--;
            }
            gesture.events.addLast(MotionEvent.obtain(event));
            samples++;
            while (samples > MAX_SAMPLES) {
                PendingGesture old = evictable(true);
                if (old == null) throw new IOException("Unowned gesture buffer accounting failed");
                discard(old, true);
            }
            return false;
        }

        private void send(MotionEvent event) throws IOException {
            Parcel parcel = Parcel.obtain();
            try {
                event.writeToParcel(parcel, 0);
                GestureBlockProtocol.writeEvent(out, owner, parcel.marshall());
                out.flush();
            } finally { parcel.recycle(); }
        }

        private void flush(PendingGesture gesture) throws IOException {
            while (!gesture.events.isEmpty()) {
                MotionEvent event = gesture.events.removeFirst();
                samples--;
                try { send(event); } finally { event.recycle(); }
            }
        }

        private void unavailable(int deviceId, long downTime) throws IOException {
            out.writeInt(GestureBlockProtocol.UNCAPTURED); out.writeInt(owner);
            out.writeInt(deviceId); out.writeLong(downTime); out.flush();
        }

        private void discard(PendingGesture gesture, boolean notify) throws IOException {
            pending.remove(gesture);
            if (notify) unavailable(gesture.deviceId, gesture.downTime);
            gesture.recycle();
        }

        void clear() {
            for (PendingGesture gesture : pending) gesture.recycle();
            pending.clear(); latest.clear(); touching.clear(); untrackedTouch = false;
        }

        private final class PendingGesture {
            final int deviceId;
            final long downTime;
            final ArrayDeque<MotionEvent> events = new ArrayDeque<>();
            MotionEvent down;
            GestureBlockProtocol.Claim claim;
            boolean authorized, ended, pilfered;

            PendingGesture(int deviceId, long downTime) { this.deviceId = deviceId; this.downTime = downTime; }

            void recycle() {
                if (down != null) { down.recycle(); down = null; }
                while (!events.isEmpty()) { events.removeFirst().recycle(); samples--; }
            }
        }
    }

    private void run() throws IOException {
        Handler main = new Handler(Looper.myLooper());
        Thread watchdog = new Thread(() -> {
            while (true) {
                SystemClock.sleep(500);
                long now = SystemClock.uptimeMillis(), busy = operationSince;
                if (now - heartbeat > GestureBlockProtocol.LEASE_MS
                        || (busy != 0 && now - busy > GestureBlockProtocol.LEASE_MS)) System.exit(0);
            }
        }, "idroid-gestures-lease");
        watchdog.setDaemon(true);
        watchdog.start();
        Thread commands = new Thread(() -> {
            try (DataInputStream in = new DataInputStream(System.in)) {
                while (true) {
                    int next = in.readInt();
                    heartbeat = SystemClock.uptimeMillis();
                    if (next == GestureBlockProtocol.HEARTBEAT) continue;
                    if (next == GestureBlockProtocol.CLAIM) {
                        GestureBlockProtocol.Claim claim = GestureBlockProtocol.readClaim(in);
                        main.post(() -> {
                            operationSince = SystemClock.uptimeMillis();
                            try { claim(claim); }
                            catch (Exception e) { e.printStackTrace(System.err); System.exit(1); }
                            finally { operationSince = 0; }
                        });
                        continue;
                    }
                    if (next < 0) throw new IOException("Invalid gesture session");
                    main.post(() -> {
                        operationSince = SystemClock.uptimeMillis();
                        try { setSession(next); }
                        catch (Exception e) { e.printStackTrace(System.err); System.exit(1); }
                        finally { operationSince = 0; }
                    });
                }
            } catch (IOException e) {
                // Closing the app's pipe (including a crash) always restores Android input.
                System.exit(0);
            }
        }, "idroid-gestures-commands");
        commands.setDaemon(true);
        out.writeInt(GestureBlockProtocol.READY);
        out.flush();
        commands.start();
        try { Looper.loop(); }
        finally {
            closeMonitor();
            try { restrict(false); } catch (Exception ignored) { }
        }
    }

    public static void main(String[] args) {
        if (Os.getuid() != 0 || args.length != 2) System.exit(1);
        try {
            HiddenApiBypass.addHiddenApiExemptions("");
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
            Looper.prepareMainLooper();
            int userId = Integer.parseInt(args[0]), displayId = Integer.parseInt(args[1]);
            if (userId < 0 || displayId < 0) throw new IllegalArgumentException("Invalid user/display");
            new GestureBlockServer(userId, displayId).run();
        } catch (Exception e) {
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }
}
