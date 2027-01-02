// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.LocalSocket;
import android.net.MacAddress;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.MessageQueue;
import android.os.SystemClock;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.Arrays;
import java.util.function.IntSupplier;

/** One Classic pairing, selected in Settings or received while visible. Main thread only. */
final class BluetoothPairing extends BroadcastReceiver {
    private static final String TAG = "iDroidCarPlay";
    private static final String PREF_BLUETOOTH = "bluetooth";
    private static final String KEY_MAC_LAST_AUDIO = "mac_last_audio";
    private static final String KEY_MAC_MANUAL_DISCONNECTED = "mac_manual_disconnected";
    private static final String KEY_MAC_MANUAL_DISCONNECT_AT = "mac_manual_disconnect_at";
    private static final String KEY_MAC_MANUAL_DISCONNECT_BOOT = "mac_manual_disconnect_boot";
    private static final String ACTION_A2DP_ACTIVE_DEVICE_CHANGED =
            "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED";
    static final int PERMISSION = 74, DISCOVERABLE = 75;
    private static final int WAIT_FOCUS = -1;
    private final Activity activity;
    private final IntSupplier bootCountSupplier;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final MessageQueue queue = Looper.getMainLooper().getQueue();
    private final Runnable timeout = this::stop;
    private final Runnable start = this::startBond;
    private final Runnable route = this::offer;
    private final Runnable recheckCar = this::recheckCarInquiry;
    final BluetoothDiscovery.AudioPeers<BluetoothDevice> audio = new BluetoothDiscovery.AudioPeers<>();
    private LocalSocket peer;
    private BluetoothDiscovery.BondWindow<BluetoothDevice> window;
    private BluetoothDevice selected, bonded;
    private long startBy;
    private boolean focused, offered, resume, incomingAudio, carRecheckPending;
    private BluetoothOutput output;
    private volatile BluetoothCarPlay carInquiry;
    private BluetoothCarPlay.Session car;
    private int boot, pending;
    private BluetoothLink macLink;
    private final Object macPrefsLock = new Object();
    private String lastMacAudioAddress;
    private boolean macPrefsLoaded;
    private String manualDisconnectedAddress;
    private long manualDisconnectAtMs;
    private BroadcastReceiver macHostWatcher;
    private Runnable macReconnectTask;

    BluetoothPairing(Activity activity) {
        this(activity, () -> readBootCount(activity));
    }

    BluetoothPairing(Activity activity, IntSupplier bootCountSupplier) {
        this.activity = activity;
        this.bootCountSupplier = bootCountSupplier;
    }

    private static int readBootCount(Context context) {
        try {
            android.content.ContentResolver resolver = context.getContentResolver();
            return resolver == null ? -1 : Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT, -1);
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    // MainActivity constructs BluetoothPower/BluetoothPairing as a field initializer before
    // Activity.attachBaseContext(). Defer SharedPreferences reads until the Activity is attached.
    private void loadMacPrefsIfNeeded() {
        synchronized (macPrefsLock) {
            if (macPrefsLoaded) return;
            try {
                android.content.SharedPreferences prefs =
                        activity.getSharedPreferences(PREF_BLUETOOTH, Context.MODE_PRIVATE);
                if (prefs != null) {
                    lastMacAudioAddress = prefs.getString(KEY_MAC_LAST_AUDIO, null);
                    String latched = prefs.getString(KEY_MAC_MANUAL_DISCONNECTED, null);
                    long savedAt = prefs.getLong(KEY_MAC_MANUAL_DISCONNECT_AT, 0L);
                    int savedBoot = prefs.getInt(KEY_MAC_MANUAL_DISCONNECT_BOOT, -1);
                    int currentBoot = bootCountSupplier.getAsInt();
                    long now = SystemClock.elapsedRealtime();
                    // Discard the persisted latch across device reboots, including when the new
                    // boot's uptime already exceeds the previous boot's disconnect timestamp.
                    boolean staleReboot = latched != null && (savedAt > now
                            || (currentBoot >= 0 && savedBoot != currentBoot));
                    if (staleReboot) {
                        manualDisconnectedAddress = null;
                        manualDisconnectAtMs = 0L;
                        prefs.edit()
                                .remove(KEY_MAC_MANUAL_DISCONNECTED)
                                .remove(KEY_MAC_MANUAL_DISCONNECT_AT)
                                .remove(KEY_MAC_MANUAL_DISCONNECT_BOOT)
                                .apply();
                    } else {
                        manualDisconnectedAddress = latched;
                        manualDisconnectAtMs = savedAt > 0L ? savedAt : 0L;
                    }
                    macPrefsLoaded = true;
                }
            } catch (RuntimeException ignored) { }
        }
    }

    private void saveLastMacAudioAddress(String address) {
        synchronized (macPrefsLock) {
            lastMacAudioAddress = address;
            macPrefsLoaded = true;
        }
        try {
            activity.getSharedPreferences(PREF_BLUETOOTH, Context.MODE_PRIVATE)
                    .edit().putString(KEY_MAC_LAST_AUDIO, address).apply();
        } catch (RuntimeException ignored) { }
    }

    private void setManualDisconnectedAddress(String address, long atMs) {
        synchronized (macPrefsLock) {
            manualDisconnectedAddress = address;
            manualDisconnectAtMs = address != null ? atMs : 0L;
            macPrefsLoaded = true;
        }
        try {
            android.content.SharedPreferences.Editor ed =
                    activity.getSharedPreferences(PREF_BLUETOOTH, Context.MODE_PRIVATE).edit();
            if (address != null) {
                ed.putString(KEY_MAC_MANUAL_DISCONNECTED, address);
                ed.putLong(KEY_MAC_MANUAL_DISCONNECT_AT, atMs);
                int bootCount = bootCountSupplier.getAsInt();
                if (bootCount >= 0) ed.putInt(KEY_MAC_MANUAL_DISCONNECT_BOOT, bootCount);
                else ed.remove(KEY_MAC_MANUAL_DISCONNECT_BOOT);
            } else {
                ed.remove(KEY_MAC_MANUAL_DISCONNECTED);
                ed.remove(KEY_MAC_MANUAL_DISCONNECT_AT);
                ed.remove(KEY_MAC_MANUAL_DISCONNECT_BOOT);
            }
            ed.apply();
        } catch (RuntimeException ignored) { }
    }

    private boolean isManualDisconnected(String address) {
        String latched;
        synchronized (macPrefsLock) {
            latched = manualDisconnectedAddress;
        }
        return address != null && latched != null && address.equalsIgnoreCase(latched);
    }

    private boolean isManualDisconnected(BluetoothDevice dev) {
        return dev != null && isManualDisconnected(dev.getAddress());
    }

    /** Upper-case address of an explicitly disconnected macOS headset still active on A2DP, or null. */
    String activeManualDisconnectAddress() {
        return activeManualDisconnectAddress(BluetoothOutput.hostA2dpAddresses(activity));
    }

    /**
     * Upper-case address of an explicitly disconnected macOS headset still present among
     * Android's connected A2DP output ports (including multi-A2DP configurations), or null.
     */
    String activeManualDisconnectAddress(java.util.Set<String> connectedA2dpAddresses) {
        if (Build.VERSION.SDK_INT < 37 || Device.current(activity) != Device.MAC) return null;
        if (connectedA2dpAddresses == null || connectedA2dpAddresses.isEmpty()) return null;
        String latched;
        synchronized (macPrefsLock) {
            loadMacPrefsIfNeeded();
            latched = manualDisconnectedAddress;
        }
        if (latched == null) return null;
        String upper = latched.toUpperCase(java.util.Locale.ROOT);
        for (String addr : connectedA2dpAddresses) {
            if (addr != null && upper.equalsIgnoreCase(addr)) return upper;
        }
        return null;
    }

    /** True while an explicit macOS Disconnect is still latched for an active Android A2DP headset. */
    boolean hasActiveManualDisconnect() {
        return activeManualDisconnectAddress() != null;
    }

    private void reconcileManualDisconnect(BluetoothAdapter adapter, BluetoothDevice active) {
        String latchedAddr;
        synchronized (macPrefsLock) {
            latchedAddr = manualDisconnectedAddress;
        }
        if (latchedAddr == null) return;
        if (active != null && active.getAddress().equalsIgnoreCase(latchedAddr)) return;
        if (BluetoothOutput.hostA2dpAddresses(activity).contains(
                latchedAddr.toUpperCase(java.util.Locale.ROOT))) return;
        boolean stillConnected = false;
        if (Build.VERSION.SDK_INT >= 37) {
            try {
                BluetoothDevice latched = adapter.getRemoteDevice(latchedAddr);
                stillConnected = latched != null && latched.isConnected(BluetoothDevice.TRANSPORT_BREDR);
            } catch (RuntimeException ignored) { }
        }
        if (!stillConnected) {
            Log.i("iDroidBluetooth", "Latched headset physically disconnected -> clearing manual Disconnect lock");
            setManualDisconnectedAddress(null, 0L);
        }
    }

    void setLink(BluetoothLink link) {
        this.macLink = link;
        if (Device.current(activity) != Device.MAC) return;
        if (link != null) {
            loadMacPrefsIfNeeded();
            ensureMacHostWatcher();
            checkMacAutoReconnect();
        } else {
            cancelMacReconnect();
        }
    }

    void onMacMonitorConnected() {
        checkMacAutoReconnect();
    }

    private void checkMacAutoReconnect() {
        if (Build.VERSION.SDK_INT < 37 || Device.current(activity) != Device.MAC
                || !focused || output != null || peer != null) return;
        loadMacPrefsIfNeeded();
        if (macLink == null) return;
        BluetoothAdapter adapter = BluetoothLink.adapter(activity);
        if (adapter == null) return;
        BluetoothDevice active = BluetoothOutput.active(activity, adapter);
        reconcileManualDisconnect(adapter, active);
        if (lastMacAudioAddress == null || isManualDisconnected(lastMacAudioAddress)) return;
        if (active != null && active.getAddress().equalsIgnoreCase(lastMacAudioAddress)) {
            Log.i("iDroidBluetooth", "Active host A2DP matches paired macOS headset -> scheduling reconnect");
            scheduleMacAutoReconnect(active, 0);
        }
    }

    private void ensureMacHostWatcher() {
        if (Build.VERSION.SDK_INT < 37 || macHostWatcher != null || Device.current(activity) != Device.MAC) return;
        BroadcastReceiver watcher = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                String action = intent.getAction();
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (dev == null) return;
                if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                    int st = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                    if (st == BluetoothProfile.STATE_CONNECTING) {
                        BluetoothInquiry.noteHostActivity(12_000);
                    } else if (st == BluetoothProfile.STATE_DISCONNECTED) {
                        BluetoothInquiry.noteHostActivity(8_000);
                        loadMacPrefsIfNeeded();
                        if (isManualDisconnected(dev)) {
                            Log.i("iDroidBluetooth", "Host A2DP disconnected -> clearing manual Disconnect lock");
                            setManualDisconnectedAddress(null, 0L);
                        }
                        cancelMacReconnect();
                        if (output != null && output.isDevice(dev)) {
                            Log.i("iDroidBluetooth", "Host watcher stopping active BluetoothOutput (A2DP disconnected)");
                            stopOutput();
                        }
                    } else if (st == BluetoothProfile.STATE_CONNECTED) {
                        BluetoothInquiry.noteHostActivity(12_000);
                        loadMacPrefsIfNeeded();
                        if (lastMacAudioAddress != null
                                && dev.getAddress().equalsIgnoreCase(lastMacAudioAddress)
                                && !isManualDisconnected(dev)
                                && output == null && peer == null) {
                            Log.i("iDroidBluetooth", "Host A2DP reconnected for paired headset -> scheduling macOS reconnect");
                            scheduleMacAutoReconnect(dev, 0);
                        }
                    }
                } else if (ACTION_A2DP_ACTIVE_DEVICE_CHANGED.equals(action)) {
                    BluetoothInquiry.noteHostActivity(12_000);
                    loadMacPrefsIfNeeded();
                    if (lastMacAudioAddress != null
                            && dev.getAddress().equalsIgnoreCase(lastMacAudioAddress)
                            && !isManualDisconnected(dev)
                            && output == null && peer == null) {
                        Log.i("iDroidBluetooth", "Host A2DP active device changed to paired headset -> scheduling macOS reconnect");
                        scheduleMacAutoReconnect(dev, 0);
                    }
                } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                    int transport = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT,
                            BluetoothDevice.TRANSPORT_AUTO);
                    if (transport == BluetoothDevice.TRANSPORT_BREDR || transport == BluetoothDevice.TRANSPORT_AUTO) {
                        BluetoothInquiry.noteHostActivity(12_000);
                    }
                } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                    int transport = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT,
                            BluetoothDevice.TRANSPORT_AUTO);
                    if (transport == BluetoothDevice.TRANSPORT_BREDR || transport == BluetoothDevice.TRANSPORT_AUTO) {
                        BluetoothInquiry.noteHostActivity(8_000);
                        loadMacPrefsIfNeeded();
                        if (isManualDisconnected(dev)) {
                            Log.i("iDroidBluetooth", "Host ACL disconnected -> clearing manual Disconnect lock");
                            setManualDisconnectedAddress(null, 0L);
                        }
                        cancelMacReconnect();
                        if (output != null && output.isDevice(dev)) {
                            Log.i("iDroidBluetooth", "Host watcher stopping active BluetoothOutput (ACL disconnected)");
                            stopOutput();
                        }
                    }
                }
            }
        };
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
            filter.addAction(ACTION_A2DP_ACTIVE_DEVICE_CHANGED);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            if (Build.VERSION.SDK_INT >= 33) {
                activity.registerReceiver(watcher, filter, Context.RECEIVER_EXPORTED);
            } else {
                activity.registerReceiver(watcher, filter);
            }
            macHostWatcher = watcher;
        } catch (RuntimeException e) {
            Log.w("iDroidBluetooth", "Failed to register macOS host A2DP watcher: " + e.getMessage());
        }
    }

    private void stopMacHostWatcher() {
        cancelMacReconnect();
        if (macHostWatcher != null) {
            try { activity.unregisterReceiver(macHostWatcher); }
            catch (IllegalArgumentException ignored) { }
            macHostWatcher = null;
        }
    }

    private void cancelMacReconnect() {
        if (macReconnectTask != null) {
            handler.removeCallbacks(macReconnectTask);
            macReconnectTask = null;
        }
    }

    private void scheduleMacAutoReconnect(BluetoothDevice dev, int attempt) {
        cancelMacReconnect();
        if (attempt >= 8 || dev == null || Device.current(activity) != Device.MAC) return;
        long delayMs = attempt == 0 ? 450L : attempt == 1 ? 800L : attempt == 2 ? 1200L : 1500L;
        Runnable task = new Runnable() {
            @Override public void run() {
                if (macReconnectTask != this) return;
                macReconnectTask = null;
                if (output != null || peer != null || isManualDisconnected(dev)) return;
                if (!focused || !activity.hasWindowFocus() || macLink == null) {
                    scheduleMacAutoReconnect(dev, attempt + 1);
                    return;
                }
                if (BluetoothOutput.keySize(activity, dev) == 0) {
                    Log.i("iDroidBluetooth", "macOS auto-reconnect waiting for host A2DP (attempt="
                            + attempt + " " + BluetoothOutput.describeKeySizeFailure(activity, dev) + ")");
                    scheduleMacAutoReconnect(dev, attempt + 1);
                    return;
                }
                BluetoothLink link = macLink;
                if (link == null) return;
                byte[] addr6 = MacAddress.fromString(dev.getAddress()).toByteArray();
                boolean sent = link.notifyHostA2dpConnected(addr6);
                Log.i("iDroidBluetooth", "Sent macOS host A2DP reconnect notice (attempt="
                        + attempt + " sent=" + sent + ")");
                if (!sent) scheduleMacAutoReconnect(dev, attempt + 1);
            }
        };
        macReconnectTask = task;
        handler.postDelayed(task, delayMs);
    }

    /** Handles an incoming audio reconnect socket ('A' + 6B MAC) from macOS ikernel. */
    void incomingAudio(LocalSocket socket, byte[] request) {
        if (Build.VERSION.SDK_INT < 37 || Device.current(activity) != Device.MAC || !focused || output != null
                || peer != null || pending != 0 || offered || request.length != 7) {
            Log.i("iDroidBluetooth", "Incoming audio reconnect skipped: focused=" + focused
                    + " output=" + (output != null) + " peer=" + (peer != null)
                    + " pending=" + pending + " offered=" + offered + " len=" + request.length);
            close(socket);
            return;
        }
        loadMacPrefsIfNeeded();
        BluetoothAdapter adapter = BluetoothLink.adapter(activity);
        if (adapter == null || !activity.hasWindowFocus()) {
            Log.i("iDroidBluetooth", "Incoming audio reconnect skipped: adapter=" + (adapter != null)
                    + " windowFocus=" + activity.hasWindowFocus());
            close(socket);
            return;
        }
        try {
            BluetoothDevice dev = adapter.getRemoteDevice(Arrays.copyOfRange(request, 1, 7));
            if (dev == null || isManualDisconnected(dev) || BluetoothOutput.keySize(activity, dev) == 0) {
                Log.i("iDroidBluetooth", "Incoming audio reconnect skipped (manual="
                        + isManualDisconnected(dev) + " "
                        + BluetoothOutput.describeKeySizeFailure(activity, dev) + ")");
                close(socket);
                return;
            }
            BluetoothClass cls = dev.getBluetoothClass();
            byte[] record = cls == null ? null : BluetoothDiscovery.bond(
                    MacAddress.fromString(dev.getAddress()).toByteArray(),
                    BluetoothInquiry.deviceClass(cls), dev.getName());
            if (record == null) {
                close(socket);
                return;
            }
            stop();
            stopCarInquiry();
            peer = socket;
            selected = bonded = dev;
            resume = true;
            incomingAudio = true;
            boot = Kernel.generation();
            watch();
            listen(15);
            if (Os.write(peer.getFileDescriptor(), record, 0, record.length) == record.length) {
                offered = true;
                window.waitForGuest(SystemClock.elapsedRealtime());
                scheduleTimeout();
                Log.i("iDroidBluetooth", "Incoming audio reconnect offered to macOS");
                return;
            }
        } catch (ErrnoException | IOException | RuntimeException e) {
            Log.w("iDroidBluetooth", "Incoming audio reconnect failed: " + e.getMessage());
        }
        stop();
    }

    // Called only for a foreground Classic inquiry following local input.
    void startCarInquiry(LocalSocket controller) {
        if (Build.VERSION.SDK_INT < 36 || !focused || !activity.hasWindowFocus()
                || !Kernel.carPlayBluetooth() || !BluetoothLink.permitted(activity)) {
            Log.i(TAG, "CarPlay inquiry not started: sdk=" + Build.VERSION.SDK_INT
                    + " focused=" + focused + " window=" + activity.hasWindowFocus()
                    + " carPlay=" + Kernel.carPlayBluetooth()
                    + " permitted=" + BluetoothLink.permitted(activity));
            close(controller);
            return;
        }
        Log.i(TAG, "CarPlay inquiry started");
        stopCarInquiry();
        carInquiry = new BluetoothCarPlay(activity, controller, this::canAcceptCar);
        carInquiry.listen();
    }

    void stopCarInquiry() {
        carRecheckPending = false;
        handler.removeCallbacks(recheckCar);
        if (carInquiry != null) carInquiry.close();
        carInquiry = null;
    }

    // Keep the Wireless iAP listener across Android's own visibility and Classic
    // pairing dialogs for this guest Settings session. onStop() still closes it,
    // and select() still requires foreground focus plus a fresh local tap.
    private boolean keepCarInquiry() {
        return peer != null && !offered && current()
                && (pending == PERMISSION || pending == DISCOVERABLE
                    || pending == WAIT_FOCUS || window != null);
    }

    private boolean canAcceptCar() {
        return (focused && activity.hasWindowFocus()) || keepCarInquiry();
    }

    private void recheckCarInquiry() {
        carRecheckPending = false;
        if (!focused && !keepCarInquiry()) stopCarInquiry();
    }

    BluetoothCarPlay.Candidate carCandidate() {
        BluetoothCarPlay inquiry = carInquiry;
        return inquiry == null ? null : inquiry.candidate();
    }

    private boolean open() throws ErrnoException {
        StructPollfd p = new StructPollfd();
        p.fd = peer.getFileDescriptor();
        p.events = (short) OsConstants.POLLIN;
        return Os.poll(new StructPollfd[]{p}, 0) == 0;
    }

    private void watch() {
        queue.addOnFileDescriptorEventListener(peer.getFileDescriptor(),
                MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT, this::check);
    }

    void select(LocalSocket socket, byte[] request, long requestedAt) {
        boolean mac = Device.current(activity) == Device.MAC;
        long clickWindowMs = mac ? 10_000 : 2000;
        boolean recent = audio.recentWindow(request, requestedAt, clickWindowMs);
        String reqAddr = null;
        if (mac && request.length == 7) {
            loadMacPrefsIfNeeded();
            try {
                reqAddr = MacAddress.fromBytes(Arrays.copyOfRange(request, 1, 7)).toString().toUpperCase(java.util.Locale.ROOT);
            } catch (IllegalArgumentException ignored) { }
        }
        if (mac && isManualDisconnected(reqAddr)) {
            boolean freshUserTap = recent && audio.lastInput() > manualDisconnectAtMs + 400;
            if (!freshUserTap) {
                Log.i("iDroidBluetooth", "Classic select blocked: manual Disconnect latched");
                close(socket);
                return;
            }
            Log.i("iDroidBluetooth", "Classic select: fresh user tap allowed past manual Disconnect lock");
        }
        boolean allowMacResume = false;
        if (Build.VERSION.SDK_INT >= 37 && mac && !recent && reqAddr != null) {
            loadMacPrefsIfNeeded();
            if (reqAddr.equalsIgnoreCase(lastMacAudioAddress)
                    && !isManualDisconnected(reqAddr) && focused && output == null) {
                BluetoothAdapter adapter = BluetoothLink.adapter(activity);
                if (adapter != null) {
                    BluetoothDevice saved = adapter.getRemoteDevice(Arrays.copyOfRange(request, 1, 7));
                    allowMacResume = saved != null && BluetoothOutput.keySize(activity, saved) > 0;
                }
            }
        }
        if ((!recent && !allowMacResume) || pending != 0 || !focused || selected != null || offered) {
            Log.i("iDroidBluetooth", "Classic select rejected: recent=" + recent
                    + " allowMacResume=" + allowMacResume
                    + " pending=" + pending + " focused=" + focused
                    + " selected=" + (selected != null) + " offered=" + offered);
            close(socket);
            return;
        }
        boolean routed = audio.routedWindow(request, requestedAt, clickWindowMs);
        BluetoothCarPlay.Session incoming = null;
        try {
            if (carInquiry != null && activity.hasWindowFocus()
                    && SystemClock.elapsedRealtime() - requestedAt <= 1500)
                incoming = carInquiry.take(audio, request, requestedAt);
        } catch (RuntimeException unavailable) {
            stopCarInquiry();
        }
        if (Build.VERSION.SDK_INT < 37 && incoming == null) {
            close(socket);
            return;
        }
        // The guest closed any unused visibility offer before paging.
        // A bond initiated here must never trigger an incoming guest prompt.
        stop();
        stopCarInquiry();
        car = incoming;
        peer = socket;
        selected = audio.takeWindow(request, requestedAt, clickWindowMs);
        audio.clear();
        boot = Kernel.generation();
        startBy = requestedAt + 1500;
        try {
            watch();
            if (car != null) {
                selected = bonded = car.peer;
                listen(10);
                offer();
                return;
            }
            if (selected != null) {
                startBond();
                return;
            }
            // An active output can only reuse its encrypted Android
            // connection. A new iOS association requires a tap after
            // the route was shown. Otherwise require a saved guest key.
            BluetoothAdapter adapter = BluetoothLink.adapter(activity);
            if (adapter == null || !current() || !activity.hasWindowFocus()
                    || SystemClock.elapsedRealtime() >= startBy) {
                stop();
                return;
            }
            BluetoothDevice saved = adapter.getRemoteDevice(Arrays.copyOfRange(request, 1, 7));
            int ks = BluetoothOutput.keySize(activity, saved);
            if (ks == 0) {
                String why = BluetoothOutput.describeKeySizeFailure(activity, saved);
                // Fresh SSP via the hostConnecting route-wait path requires a matching
                // reported device with user input after that report (routed).
                boolean hostConnecting = mac && routed && saved != null
                        && saved.getBondState() == BluetoothDevice.BOND_BONDED
                        && (adapter.getProfileConnectionState(BluetoothProfile.A2DP)
                                == BluetoothProfile.STATE_CONNECTING
                            || adapter.getProfileConnectionState(BluetoothProfile.HEADSET)
                                != BluetoothProfile.STATE_DISCONNECTED
                            || (Build.VERSION.SDK_INT >= 37
                                && saved.isConnected(BluetoothDevice.TRANSPORT_BREDR)));
                if (hostConnecting) {
                    Log.i("iDroidBluetooth", "Classic select: host headset connecting, waiting for A2DP route ("
                            + why + ")");
                    try {
                        if (open() && Os.write(peer.getFileDescriptor(), new byte[]{'B'}, 0, 1) == 1) {
                            selected = bonded = saved;
                            resume = false;
                            listen(12);
                            startBy = window.waitForRoute(SystemClock.elapsedRealtime());
                            scheduleTimeout();
                            offer();
                            return;
                        }
                    } catch (ErrnoException | IOException ignored) { }
                }
                Log.i("iDroidBluetooth", "Classic select: no active A2DP keySize for device (routed="
                        + routed + " " + why + ")");
                stop();
                return;
            }
            Log.i("iDroidBluetooth", "Classic select: active A2DP device ready (keySize=" + ks + " routed=" + routed + ")");
            selected = bonded = saved;
            // Fresh SSP requires a matching route report followed by user input (routed).
            // All other existing Android bonds (including allowMacResume, unrelated input,
            // or input before a route report) strictly require saved link-key resume ('R').
            resume = !routed;
            listen(10);
            offer();
        } catch (RuntimeException unavailable) {
            stop();
        }
    }

    private void startBond() {
        if (selected == null) return;
        try {
            BluetoothAdapter adapter = BluetoothLink.adapter(activity);
            if (!focused || !activity.hasWindowFocus() || !current() || !open() || adapter == null
                    || !adapter.isEnabled() || SystemClock.elapsedRealtime() >= startBy) {
                stop();
                return;
            }
            int bondState = selected.getBondState();
            if (bondState == BluetoothDevice.BOND_BONDED) {
                // Device is already bonded on Android (e.g. AirPods seen in pairing mode or
                // re-discovered). Reuse the existing Android bond and wait for A2DP if needed.
                bonded = selected;
                if (BluetoothOutput.keySize(activity, bonded) > 0) {
                    Log.i("iDroidBluetooth", "Classic select: reusing already-bonded active A2DP device");
                    listen(10);
                    offer();
                    return;
                }
                Log.i("iDroidBluetooth", "Classic select: device already bonded, waiting for Android A2DP route");
                if (!open() || Os.write(peer.getFileDescriptor(), new byte[]{'B'}, 0, 1) != 1) {
                    stop();
                    return;
                }
                listen(12);
                startBy = window.waitForRoute(SystemClock.elapsedRealtime());
                scheduleTimeout();
                offer();
                return;
            }
            if (bondState != BluetoothDevice.BOND_NONE) {
                stop();
                return;
            }
            // The inquiry worker may still be cancelling our own search.
            // Never cancel someone else's discovery to make room.
            if (adapter.isDiscovering()) {
                handler.postDelayed(start, 100);
                return;
            }
            if (!BluetoothInquiry.idle(activity, adapter) || !open()) {
                stop();
                return;
            }
            listen(BluetoothDiscovery.BondWindow.VISIBLE_SECONDS);
            if (!open() || selected.getBondState() != BluetoothDevice.BOND_NONE) {
                stop();
                return;
            }
            Log.i("iDroidBluetooth", "Classic select: starting createBond(TRANSPORT_BREDR)");
            if (!selected.createBond(BluetoothDevice.TRANSPORT_BREDR)) stop();
        } catch (ErrnoException | IOException | RuntimeException unavailable) {
            stop();
        }
    }

    // Take ownership of the nonblocking visibility socket. The guest closes
    // it on page exit, reset or power off, even while a system dialog is up.
    void request(LocalSocket socket) {
        if (peer != null || pending != 0 || !focused || (carInquiry != null && carInquiry.waitingForSelection())) {
            close(socket);
            return;
        }
        peer = socket;
        boot = Kernel.generation();
        prompt(true);
    }

    private void prompt(boolean askPermission) {
        pending = 0;
        try {
            // The intent can also enable Bluetooth. Never present it with a
            // disabled, transitioning or already discoverable adapter.
            BluetoothAdapter adapter = BluetoothLink.adapter(activity);
            if (!current() || !focused || !activity.hasWindowFocus() || adapter == null
                    || !adapter.isEnabled() || adapter.getScanMode() != BluetoothAdapter.SCAN_MODE_CONNECTABLE
                    || (!askPermission && !BluetoothInquiry.idle(activity, adapter))) {
                stop();
                return;
            }
            if (!open()) {
                stop();
                return;
            }
            if (askPermission) watch();
            if (activity.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                    != PackageManager.PERMISSION_GRANTED) {
                if (!askPermission) {
                    stop();
                    return;
                }
                pending = PERMISSION;
                activity.requestPermissions(new String[]{Manifest.permission.BLUETOOTH_ADVERTISE}, PERMISSION);
                return;
            }
            pending = DISCOVERABLE;
            activity.startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                    .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION,
                            BluetoothDiscovery.BondWindow.VISIBLE_SECONDS), DISCOVERABLE);
        } catch (ErrnoException | RuntimeException unavailable) {
            pending = 0;
            stop();
        }
    }

    void permissionResult(boolean granted) {
        if (pending != PERMISSION) return;
        pending = 0;
        if (!granted || peer == null || !current()) stop();
        else if (focused) prompt(false);
        else pending = WAIT_FOCUS;
    }

    void result(int seconds) {
        if (pending != DISCOVERABLE) return;
        pending = 0;
        if (peer == null || seconds <= 0 || !current()) {
            stop();
            return;
        }
        try { listen(seconds); }
        catch (RuntimeException unavailable) { stop(); }
    }

    private void listen(int seconds) {
        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        if (Build.VERSION.SDK_INT < 37) filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        // The app neither receives pairing codes nor confirms Android requests.
        activity.registerReceiver(this, filter, Manifest.permission.BLUETOOTH_PRIVILEGED, null,
                Build.VERSION.SDK_INT >= 33 ? Context.RECEIVER_EXPORTED : 0);
        window = new BluetoothDiscovery.BondWindow<>(seconds, SystemClock.elapsedRealtime());
        scheduleTimeout();
    }

    private void scheduleTimeout() {
        handler.removeCallbacks(timeout);
        handler.postDelayed(timeout, window.remaining(SystemClock.elapsedRealtime()));
    }

    private boolean current() {
        return Kernel.generation() == boot && BluetoothLink.guest(Device.current(activity))
                && !activity.isFinishing() && !activity.isDestroyed() && !activity.isInPictureInPictureMode();
    }

    void focus(boolean foreground) {
        focused = foreground;
        if (foreground) {
            carRecheckPending = false;
            handler.removeCallbacks(recheckCar);
            checkMacAutoReconnect();
        } else {
            if (!keepCarInquiry() && !(carRecheckPending && current())) stopCarInquiry();
            audio.input(0);
            handler.removeCallbacks(route);
        }
        if (output != null && !output.focus(foreground)) stopOutput();
        if (peer == null) return;
        if (!current() || (offered && !foreground)) {
            stop();
            stopCarInquiry();
        } else if (foreground && pending == WAIT_FOCUS) prompt(false);
        else if (foreground && bonded != null) offer();
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (window == null) return;
        String action = intent.getAction();
        long now = SystemClock.elapsedRealtime();
        if (!current() || window.remaining(now) == 0
                || BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            stop();
            return;
        }
        try {
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (device == null || (selected != null && !selected.equals(device))) return;
            if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                if (intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
                        == BluetoothDevice.TRANSPORT_BREDR) window.observeClassicLink(device);
                return;
            }
            if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) return;
            int old = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1);
            int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
            if (old == BluetoothDevice.BOND_NONE && state == BluetoothDevice.BOND_BONDING) {
                BluetoothAdapter adapter = BluetoothLink.adapter(activity);
                boolean visible = adapter != null
                        && adapter.getScanMode() == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE;
                if (window.start(device, selected != null || visible, now)) scheduleTimeout();
                else stop();
            } else if (window.matches(device)) {
                if (old != BluetoothDevice.BOND_BONDING || state != BluetoothDevice.BOND_BONDED) {
                    stop();
                    return;
                }
                if (bonded != null) return;
                if (selected != null) {
                    // Start a separate, one-shot A2DP wait on both ends.
                    // The guest can still cancel while Android selects the route.
                    if (!open() || Os.write(peer.getFileDescriptor(), new byte[]{'B'}, 0, 1) != 1) {
                        stop();
                        return;
                    }
                    startBy = window.waitForRoute(now);
                    scheduleTimeout();
                }
                bonded = device;
                if (focused) offer();
            }
        } catch (ErrnoException | IOException | RuntimeException unavailable) {
            stop();
        }
    }

    private boolean valid() {
        if (!focused || !activity.hasWindowFocus() || !current() || window == null
                || window.remaining(SystemClock.elapsedRealtime()) == 0
                || bonded == null || bonded.getBondState() != BluetoothDevice.BOND_BONDED) return false;
        if (car != null) return car.peer.equals(bonded) && Kernel.carPlayBluetooth() && car.keySize() >= 0;
        if (Build.VERSION.SDK_INT >= 37)
            return bonded.getBondStatus(BluetoothDevice.TRANSPORT_BREDR) != null;
        // Older releases have no transport-specific bond query. For a
        // dual-mode peer require a Classic link observed in this window.
        return bonded.getType() == BluetoothDevice.DEVICE_TYPE_CLASSIC || window.sawClassicLink(bonded);
    }

    private void offer() {
        if (offered) return;
        handler.removeCallbacks(route);
        try {
            if (valid()) {
                // Android can announce BOND_BONDED before selecting A2DP.
                if (selected != null && car == null && BluetoothOutput.keySize(activity, bonded) == 0) {
                    if (!resume && SystemClock.elapsedRealtime() < startBy && open()) {
                        handler.postDelayed(route, 200);
                        return;
                    }
                    stop();
                    return;
                }
                BluetoothClass cls = bonded.getBluetoothClass();
                if (car != null && Os.write(peer.getFileDescriptor(), new byte[]{'S'}, 0, 1) != 1) {
                    stop();
                    return;
                }
                byte[] record = resume ? new byte[]{'R'} : cls == null ? null : BluetoothDiscovery.bond(
                        MacAddress.fromString(bonded.getAddress()).toByteArray(),
                        BluetoothInquiry.deviceClass(cls), bonded.getName());
                if (record != null && Os.write(peer.getFileDescriptor(), record, 0, record.length) == record.length) {
                    offered = true;
                    window.waitForGuest(SystemClock.elapsedRealtime());
                    scheduleTimeout();
                    return;
                }
            }
        } catch (ErrnoException | IOException | RuntimeException ignored) { }
        stop();
    }

    // A guest confirmation needs a fresh check of the same Android bond.
    // No reply on cancellation, a closed peer or lost foreground access.
    private int check(FileDescriptor fd, int events) {
        if (peer == null || peer.getFileDescriptor() != fd) return 0;
        try {
            byte[] request = new byte[2];
            if (offered && Os.read(fd, request, 0, 2) == 1 && request[0] == '?' && valid()) {
                if (selected == null) {
                    Os.write(fd, new byte[]{'Y'}, 0, 1);
                } else {
                    int size = car == null ? BluetoothOutput.keySize(activity, bonded) : car.keySize();
                    byte[] verified = {(byte) (car == null ? 'A' : 'S'), (byte) size};
                    if ((car == null ? size > 0 : size >= 0) && Os.write(fd, verified, 0, 2) == 2) {
                        Log.i("iDroidBluetooth", "Classic verified (keySize=" + size + ", starting BluetoothOutput)");
                        final BluetoothDevice activeDevice = bonded;
                        if (Device.current(activity) == Device.MAC && car == null && activeDevice != null) {
                            saveLastMacAudioAddress(activeDevice.getAddress());
                            setManualDisconnectedAddress(null, 0L);
                            cancelMacReconnect();
                        }
                        BluetoothOutput sink = new BluetoothOutput(activity, activeDevice, peer, car,
                                incomingAudio,
                                (ended, dev, manual) -> handler.post(() -> onOutputEnded(ended, dev, manual)));
                        car = null; // ownership passes to the output worker
                        LocalSocket owned = peer;
                        detach();
                        output = sink;
                        try { new Thread(sink, "bt-audio").start(); }
                        catch (RuntimeException unavailable) { close(owned); stop(); }
                        return 0;
                    }
                }
            }
        } catch (ErrnoException | IOException | RuntimeException ignored) { }
        stop();
        return 0;
    }

    private void onOutputEnded(BluetoothOutput ended, BluetoothDevice dev, boolean manual) {
        if (output == ended) output = null;
        if (manual && dev != null && Device.current(activity) == Device.MAC) {
            setManualDisconnectedAddress(dev.getAddress(), SystemClock.elapsedRealtime());
            cancelMacReconnect();
            Log.i("iDroidBluetooth", "Manual Disconnect latched");
        }
    }

    private void stopOutput() {
        if (output != null) {
            output.stop();
            output = null;
        }
    }

    void stopAll() {
        stopMacHostWatcher();
        stop();
    }

    void stop() {
        if (pending == WAIT_FOCUS) pending = 0;
        stopOutput();
        if (car != null) car.close();
        car = null;
        if (peer == null) return;
        LocalSocket socket = peer;
        detach();
        close(socket);
        if (!focused && carInquiry != null && !keepCarInquiry()) {
            if (!current()) stopCarInquiry();
            else {
                carRecheckPending = true;
                handler.removeCallbacks(recheckCar);
                handler.postDelayed(recheckCar, 500);
            }
        }
    }

    private void detach() {
        handler.removeCallbacks(start);
        handler.removeCallbacks(route);
        handler.removeCallbacks(timeout);
        if (window != null) {
            try {
                activity.unregisterReceiver(this);
            } catch (IllegalArgumentException ignored) {
                // Already unregistered during teardown; finish releasing listener and state.
            }
        }
        queue.removeOnFileDescriptorEventListener(peer.getFileDescriptor());
        peer = null;
        resume = offered = incomingAudio = false;
        window = null;
        selected = null;
        bonded = null;
        // An outstanding system result still belongs to this request.
        // Discard it before accepting another request with the same code.
    }

    private static void close(LocalSocket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }
}
