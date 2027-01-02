// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.EncryptionStatus;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.LocalSocket;
import android.os.Build;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/** One foreground guest link, either verified A2DP or a selected secure iAP2 socket. */
final class BluetoothOutput implements BluetoothSink.Output, Runnable {
    private static final AudioAttributes MEDIA = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();

    private final Context context;
    private final BluetoothDevice device;
    private final LocalSocket socket;
    private final FileDescriptor fd;
    private final int generation;
    private final boolean mac;
    private final boolean incomingAudio;
    private final BluetoothCarPlay.Session car;
    private final LifecycleListener lifecycle;
    private static final class TrackHandle {
        final AudioTrack track;
        int refs = 1;  // owned by BluetoothOutput.track until retired by pause()
        boolean routed;  // true once AudioFlinger confirmed exclusive routing to target headset

        TrackHandle(AudioTrack track) {
            this.track = track;
        }
    }

    private static final long ROUTE_WAIT_MS = 100;
    private static final long ROUTE_POLL_MS = 5;

    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    private static final String EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE";

    interface ActiveListener {
        void onBluetoothAudioActiveChanged();
    }

    interface LifecycleListener {
        void onEnded(BluetoothOutput output, BluetoothDevice device, boolean guestManualDisconnect);
    }

    private static final Object activeLock = new Object();
    private static final LinkedHashMap<BluetoothOutput, String> activeMacOutputs =
            new LinkedHashMap<>();
    private static ActiveListener activeListener;

    private static String latestActiveMacAddressLocked() {
        String latest = null;
        for (String addr : activeMacOutputs.values()) {
            if (addr != null) latest = addr;
        }
        return latest;
    }

    static boolean isMacAudioActive() {
        return activeMacAudioAddress() != null;
    }

    /** Verified upper-case MAC address of the active macOS Bluetooth audio headset, or null. */
    static String activeMacAudioAddress() {
        synchronized (activeLock) {
            return latestActiveMacAddressLocked();
        }
    }

    static void setActiveListener(ActiveListener listener) {
        synchronized (activeLock) {
            activeListener = listener;
        }
    }

    private static void setMacAudioState(BluetoothOutput owner, boolean active, String address) {
        ActiveListener listener = null;
        synchronized (activeLock) {
            String before = latestActiveMacAddressLocked();
            if (active) {
                String norm = address != null && !address.isEmpty()
                        ? address.toUpperCase(Locale.ROOT) : null;
                activeMacOutputs.remove(owner);
                if (norm != null) activeMacOutputs.put(owner, norm);
            } else {
                activeMacOutputs.remove(owner);
            }
            String after = latestActiveMacAddressLocked();
            if (!Objects.equals(before, after)) listener = activeListener;
        }
        if (listener != null) {
            listener.onBluetoothAudioActiveChanged();
        }
    }

    static int stepToAvrcp(int step, int maxStep) {
        if (maxStep <= 0) return 0;
        int clamped = Math.max(0, Math.min(maxStep, step));
        return Math.max(0, Math.min(127, Math.round(clamped * 127f / maxStep)));
    }

    static int avrcpToStep(int avrcpVol, int maxStep) {
        if (maxStep <= 0) return 0;
        int clamped = Math.max(0, Math.min(127, avrcpVol));
        return Math.max(0, Math.min(maxStep, Math.round(clamped * maxStep / 127f)));
    }

    private final Object sendLock = new Object();
    private final Object volLock = new Object();
    private volatile boolean stopped;
    private volatile boolean blurred; // the panel has lost its focus since this link opened
    private volatile boolean guestManualDisconnect;
    private TrackHandle track; // guarded by this
    private volatile BluetoothAapChannel aapChannel;
    private int lastKnownStep = -1;
    private int lastAvrcpVol = -1;
    private long lastMacSetAtMs;

    BluetoothOutput(Context context, BluetoothDevice device, LocalSocket socket, BluetoothCarPlay.Session car) {
        this(context, device, socket, car, false, null);
    }

    BluetoothOutput(Context context, BluetoothDevice device, LocalSocket socket,
                    BluetoothCarPlay.Session car, boolean incomingAudio, LifecycleListener lifecycle) {
        this.context = context.getApplicationContext();
        this.device = device;
        this.socket = socket;
        fd = socket.getFileDescriptor();
        generation = Kernel.generation();
        this.mac = Device.current(this.context) == Device.MAC;
        this.incomingAudio = incomingAudio;
        this.car = car;
        this.lifecycle = lifecycle;
    }

    boolean isDevice(BluetoothDevice other) {
        return other != null && device.getAddress().equalsIgnoreCase(other.getAddress());
    }

    private static boolean matches(AudioDeviceInfo port, BluetoothDevice device) {
        return port != null && port.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                && device.getAddress().equalsIgnoreCase(port.getAddress());
    }

    // Before a player exists, getAudioDevicesForAttributes can predict
    // the speaker even with a connected A2DP port. Inspect the actual
    // output ports and reject multiple sinks or redacted addresses.
    private static AudioDeviceInfo port(Context context) {
        AudioManager manager = context.getSystemService(AudioManager.class);
        if (manager == null) return null;
        AudioDeviceInfo result = null;
        for (AudioDeviceInfo info : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (info.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue;
            if (result != null) return null;
            result = info;
        }
        return result;
    }

    /** Upper-case MAC addresses of all connected Android A2DP output ports (supports multi-A2DP). */
    static Set<String> hostA2dpAddresses(Context context) {
        if (context == null) return Collections.emptySet();
        AudioManager manager = context.getSystemService(AudioManager.class);
        if (manager == null) return Collections.emptySet();
        Set<String> addresses = null;
        for (AudioDeviceInfo info : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (info.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue;
            String address = info.getAddress();
            if (address == null) continue;
            String upper = address.toUpperCase(Locale.ROOT);
            if (!BluetoothAdapter.checkBluetoothAddress(upper)) continue;
            if (addresses == null) addresses = new HashSet<>();
            addresses.add(upper);
        }
        return addresses == null ? Collections.emptySet() : Collections.unmodifiableSet(addresses);
    }

    static BluetoothDevice active(Context context, BluetoothAdapter adapter) {
        AudioDeviceInfo info = port(context);
        if (info == null) return null;
        String address = info.getAddress().toUpperCase(Locale.ROOT);
        if (!BluetoothAdapter.checkBluetoothAddress(address)) return null;
        BluetoothDevice device = adapter.getRemoteDevice(address);
        return keySize(context, device) != 0 ? device : null;
    }

    // A bond by itself is not an audio connection. Do not change the host's
    // active device, connect a profile, or accept an ambiguous media route.
    static int keySize(Context context, BluetoothDevice device) {
        if (Build.VERSION.SDK_INT < 37 || device == null) return 0;
        BluetoothAdapter adapter = BluetoothLink.adapter(context);
        if (adapter == null || adapter.getProfileConnectionState(BluetoothProfile.A2DP)
                != BluetoothProfile.STATE_CONNECTED || !matches(port(context), device)
                || device.getBondStatus(BluetoothDevice.TRANSPORT_BREDR) == null
                || !device.isConnected(BluetoothDevice.TRANSPORT_BREDR)) return 0;
        EncryptionStatus status = device.getEncryptionStatus(BluetoothDevice.TRANSPORT_BREDR);
        int bytes = status == null ? 0 : status.getKeySize();
        return bytes >= 7 && bytes <= 16 ? bytes : 0;
    }

    /** Human-readable breakdown of why {@link #keySize} returned 0 (no MAC PII). */
    static String describeKeySizeFailure(Context context, BluetoothDevice device) {
        BluetoothAdapter adapter = BluetoothLink.adapter(context);
        if (adapter == null) return "adapter=null";
        int a2dpState = adapter.getProfileConnectionState(BluetoothProfile.A2DP);
        int hfpState = adapter.getProfileConnectionState(BluetoothProfile.HEADSET);
        AudioDeviceInfo p = port(context);
        boolean portMatches = matches(p, device);
        boolean hasPort = p != null;
        boolean bonded = device != null && Build.VERSION.SDK_INT >= 37
                && device.getBondStatus(BluetoothDevice.TRANSPORT_BREDR) != null;
        boolean bredrConn = device != null && (Build.VERSION.SDK_INT < 37
                || device.isConnected(BluetoothDevice.TRANSPORT_BREDR));
        int encBytes = -1;
        if (device != null && Build.VERSION.SDK_INT >= 37 && bonded && bredrConn) {
            EncryptionStatus st = device.getEncryptionStatus(BluetoothDevice.TRANSPORT_BREDR);
            encBytes = st == null ? -1 : st.getKeySize();
        }
        return "a2dp=" + a2dpState + " hfp=" + hfpState + " hasPort=" + hasPort
                + " portMatch=" + portMatches + " bondBrEdr=" + bonded
                + " bredrConn=" + bredrConn + " enc=" + encBytes;
    }

    // Android's own Wi-Fi prompt takes the panel's focus. A car can turn off
    // its access point as soon as this link closes, so keep the link for as
    // long as the approved request lasts, and no longer than that even if the
    // focus is back first. A speaker still closes with the focus.
    private boolean allowed() {
        // On macOS keep an active Bluetooth headset link across transient system overlays
        // (Bluetooth connection toast, volume HUD, etc.); BluetoothPower.stop() still tears it
        // down when the activity actually leaves foreground (onStop).
        return mac || !blurred || (car != null && car.joining());
    }

    /** Main thread. False if the link has to close with the focus. */
    boolean focus(boolean foreground) {
        if (!foreground) blurred = true;
        return allowed();
    }

    private void checkHostVolumeChange(AudioManager am, int maxStep, BluetoothSink sink) {
        if (am == null || stopped) return;
        int step = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int notifyVol = -1;
        synchronized (volLock) {
            if (lastKnownStep < 0) {
                lastKnownStep = step;
                lastAvrcpVol = stepToAvrcp(step, maxStep);
                return;
            }
            if (step == lastKnownStep) return;
            if (SystemClock.uptimeMillis() - lastMacSetAtMs < 200) return;
            lastKnownStep = step;
            lastAvrcpVol = stepToAvrcp(step, maxStep);
            notifyVol = lastAvrcpVol;
        }
        if (notifyVol >= 0) sink.notifyVolumeChanged(notifyVol);
    }

    @Override public void run() {
        BluetoothAapChannel aap = null;
        int applePid = 0;
        if (mac && car == null && Build.VERSION.SDK_INT >= 37) {
            applePid = BluetoothAapChannel.inferAppleProductId(device);
            if (applePid != 0) {
                aap = new BluetoothAapChannel(device);
                aapChannel = aap;
                Log.i("iDroidBluetooth", "BluetoothOutput: Apple AAP enabled (pid=0x"
                        + Integer.toHexString(applePid) + ")");
            }
        }
        AudioManager audioManager = (mac && car == null) ? context.getSystemService(AudioManager.class) : null;
        int maxStep = audioManager != null ? Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) : 15;
        BluetoothSink.AvrcpVolume avrcp = null;
        if (mac && car == null) {
            avrcp = new BluetoothSink.AvrcpVolume() {
                @Override public int getVolume() {
                    if (audioManager == null) return 64;
                    int step = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                    synchronized (volLock) {
                        if (step == lastKnownStep && lastAvrcpVol >= 0) return lastAvrcpVol;
                        lastKnownStep = step;
                        lastAvrcpVol = stepToAvrcp(step, maxStep);
                        return lastAvrcpVol;
                    }
                }

                @Override public int setVolume(int volume) {
                    int clamped = Math.max(0, Math.min(127, volume));
                    if (audioManager == null) return clamped;
                    int step = avrcpToStep(clamped, maxStep);
                    synchronized (volLock) {
                        lastKnownStep = step;
                        lastAvrcpVol = clamped;
                        lastMacSetAtMs = SystemClock.uptimeMillis();
                    }
                    try {
                        if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) != step) {
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, step, 0);
                        }
                    } catch (RuntimeException e) {
                        Log.w("iDroidBluetooth", "AVRCP setStreamVolume failed: " + e.getMessage());
                    }
                    return clamped;
                }
            };
        }
        BluetoothSink sink = car == null
                ? new BluetoothSink(this, aap, applePid, avrcp)
                : new BluetoothSink(this, car, false);
        if (car != null) car.attachOwner();
        boolean macAudioMarked = false;
        BroadcastReceiver volumeReceiver = null;
        BroadcastReceiver btStateReceiver = null;
        if (car == null) {
            BroadcastReceiver btRx = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    if (stopped) return;
                    String action = intent.getAction();
                    if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                        int st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF);
                        if (st != BluetoothAdapter.STATE_ON) {
                            Log.i("iDroidBluetooth", "BluetoothOutput stopping: adapter state=" + st);
                            stop();
                        }
                        return;
                    }
                    BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (!isDevice(dev)) return;
                    if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                        int st = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                        if (st == BluetoothProfile.STATE_DISCONNECTED || st == BluetoothProfile.STATE_DISCONNECTING) {
                            Log.i("iDroidBluetooth", "BluetoothOutput stopping: host A2DP state=" + st);
                            stop();
                        }
                    } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                        int transport = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT,
                                BluetoothDevice.TRANSPORT_AUTO);
                        if (transport == BluetoothDevice.TRANSPORT_BREDR
                                || transport == BluetoothDevice.TRANSPORT_AUTO) {
                            Log.i("iDroidBluetooth", "BluetoothOutput stopping: host ACL disconnected (transport="
                                    + transport + ")");
                            stop();
                        }
                    } else if (BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                        int st = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                        if (st == BluetoothProfile.STATE_DISCONNECTED && keySize(context, device) == 0) {
                            Log.i("iDroidBluetooth", "BluetoothOutput stopping: host HFP disconnected and A2DP gone");
                            stop();
                        }
                    }
                }
            };
            try {
                IntentFilter btFilter = new IntentFilter();
                btFilter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
                btFilter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
                btFilter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
                btFilter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
                if (Build.VERSION.SDK_INT >= 33) {
                    context.registerReceiver(btRx, btFilter, Context.RECEIVER_EXPORTED);
                } else {
                    context.registerReceiver(btRx, btFilter);
                }
                btStateReceiver = btRx;
            } catch (RuntimeException e) {
                Log.w("iDroidBluetooth", "Failed to register BT disconnect receiver: " + e.getMessage());
            }
        }
        if (mac && car == null) {
            setMacAudioState(this, true, device != null ? device.getAddress() : null);
            macAudioMarked = true;
            if (audioManager != null) {
                int initStep = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                synchronized (volLock) {
                    lastKnownStep = initStep;
                    lastAvrcpVol = stepToAvrcp(initStep, maxStep);
                }
                BroadcastReceiver rx = new BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent intent) {
                        if (!ACTION_VOLUME_CHANGED.equals(intent.getAction())) return;
                        int stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1);
                        if (stream != AudioManager.STREAM_MUSIC) return;
                        checkHostVolumeChange(audioManager, maxStep, sink);
                    }
                };
                try {
                    IntentFilter filter = new IntentFilter(ACTION_VOLUME_CHANGED);
                    if (Build.VERSION.SDK_INT >= 33) {
                        context.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED);
                    } else {
                        context.registerReceiver(rx, filter);
                    }
                    volumeReceiver = rx;
                } catch (RuntimeException e) {
                    Log.w("iDroidBluetooth", "Failed to register volume receiver: " + e.getMessage());
                }
            }
        }
        try (LocalSocket owned = socket) {
            StructPollfd p = new StructPollfd();
            p.fd = fd;
            p.events = (short) OsConstants.POLLIN;
            StructPollfd[] fds = {p};
            byte[] data = new byte[BluetoothSink.MTU + 5];
            long checkAt = 0;
            long discoverAt = car == null || !CarPlay.enabled(context) ? Long.MAX_VALUE
                    : SystemClock.elapsedRealtime() + 1500;
            long incomingAudioAt = (mac && car == null && incomingAudio)
                    ? SystemClock.elapsedRealtime() + 200 : Long.MAX_VALUE;
            while (!stopped && generation == Kernel.generation()) {
                long now = SystemClock.elapsedRealtime();
                if (now >= checkAt) {
                    if (!allowed()) {
                        Log.i("iDroidBluetooth", "BluetoothOutput stopping: focus lost");
                        break;
                    }
                    if (car != null) {
                        if (!Kernel.carPlayBluetooth() || !BluetoothLink.permitted(context) || car.keySize() < 0) break;
                    } else if (keySize(context, device) == 0) {
                        Log.i("iDroidBluetooth", "BluetoothOutput stopping: Android A2DP disconnected (keySize=0)");
                        break;
                    }
                    if (audioManager != null) checkHostVolumeChange(audioManager, maxStep, sink);
                    checkAt = now + 250;
                }
                if (now >= discoverAt) {
                    discoverAt = Long.MAX_VALUE;
                    sink.startCarPlayClient();
                }
                if (now >= incomingAudioAt) {
                    incomingAudioAt = Long.MAX_VALUE;
                    sink.startIncomingAudioClient();
                }
                boolean rfcommLive = false;
                if (car != null) {
                    // Drain any queued input from a retiring reader before switching to a
                    // staged replacement and triggering guest-side CarPlay restart.
                    car.pump();
                    if (car.consumeReattachNeeded()) {
                        discoverAt = Long.MAX_VALUE;
                        sink.restartCarPlayClient();
                    }
                    rfcommLive = car.hasAttachedSocket();
                }
                // Poll at 10 ms only while RFCOMM is actively streaming iAP2; once the head unit
                // hands off to Wi-Fi CarPlay and drops RFCOMM, drop back to 250 ms to avoid
                // 100 Hz idle wakeups while the virtual ACL stays open.
                if (Os.poll(fds, rfcommLive ? 10 : 250) == 0) continue;
                // On SOCK_SEQPACKET a peer write followed by immediate close can surface
                // POLLIN | POLLHUP together; drain readable packets before treating hangup as EOF.
                if ((p.revents & OsConstants.POLLIN) == 0) {
                    Log.i("iDroidBluetooth", "BluetoothOutput stopping: poll revents=0x"
                            + Integer.toHexString(p.revents));
                    break;
                }
                int n = Os.read(fd, data, 0, data.length);
                if (n == 1 && data[0] == 'D') {
                    guestManualDisconnect = true;
                    Log.i("iDroidBluetooth", "BluetoothOutput stopping: guest manual Disconnect (HCI 0x0406)");
                    break;
                }
                if (n <= 0 || n == data.length || stopped) {
                    Log.i("iDroidBluetooth", "BluetoothOutput stopping: read n=" + n + " stopped=" + stopped);
                    break;
                }
                sink.receive(Arrays.copyOf(data, n));
            }
        } catch (ErrnoException | IOException | RuntimeException e) {
            Log.w("iDroidBluetooth", "BluetoothOutput ended with error: " + e);
        } finally {
            if (btStateReceiver != null) {
                try { context.unregisterReceiver(btStateReceiver); }
                catch (IllegalArgumentException ignored) { }
            }
            if (volumeReceiver != null) {
                try { context.unregisterReceiver(volumeReceiver); }
                catch (IllegalArgumentException ignored) { }
            }
            if (macAudioMarked) setMacAudioState(this, false, null);
            sink.close();
            stop();
            if (lifecycle != null) lifecycle.onEnded(this, device, guestManualDisconnect);
        }
    }

    @Override public void log(String message) {
        Log.i("iDroidBluetooth", message);
    }

    @Override public void onAapLinkLost() {
        if (stopped) return;
        Log.i("iDroidBluetooth", "BluetoothOutput stopping: AAP L2CAP 0x1001 EOF/closed");
        stop();
    }

    @Override public void send(byte[] pdu) throws IOException {
        try {
            synchronized (sendLock) {
                if (stopped || Os.write(fd, pdu, 0, pdu.length) != pdu.length) throw new IOException();
            }
        } catch (ErrnoException e) {
            throw new IOException(e);
        }
    }

    private void releaseRef(TrackHandle handle) {
        boolean destroy;
        synchronized (this) {
            destroy = --handle.refs == 0;
        }
        if (destroy) handle.track.release();
    }

    @Override public void play(int rate, short[] samples, int count) throws IOException {
        if (car != null) throw new IOException("No A2DP route");
        TrackHandle handle;
        synchronized (this) {
            if (stopped) throw new IOException();
            if (track == null) {
                AudioDeviceInfo target = port(context);
                if (!matches(target, device)) throw new IOException();
                AudioTrack created = new AudioTrack.Builder()
                        .setAudioAttributes(MEDIA)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .setSampleRate(rate).build())
                        .setTransferMode(AudioTrack.MODE_STREAM).build();
                try {
                    if (!created.setPreferredDevice(target)) throw new IOException();
                    created.play();
                } catch (IOException | RuntimeException e) {
                    created.release();
                    throw e;
                }
                track = new TrackHandle(created);
            }
            handle = track;
            handle.refs++;
        }
        // The preferred device is only a hint. Verify exclusive routing to the
        // target headset before writing every batch.
        try {
            AudioTrack player = handle.track;
            List<AudioDeviceInfo> routes = player.getRoutedDevices();
            if (routes.isEmpty() && !handle.routed) {
                // AudioFlinger can briefly report an empty route list right after play()
                // before the mixer attaches the stream. Bound-wait while the target A2DP
                // port remains present; never write guest PCM until exclusive routing is confirmed.
                long deadlineNs = System.nanoTime() + ROUTE_WAIT_MS * 1_000_000L;
                while (routes.isEmpty() && !stopped && matches(port(context), device)
                        && System.nanoTime() < deadlineNs) {
                    try { Thread.sleep(ROUTE_POLL_MS); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    routes = player.getRoutedDevices();
                }
            }
            if (routes.size() != 1 || !matches(routes.get(0), device)) {
                throw new IOException("AudioTrack not exclusively routed to A2DP device (routes="
                        + routes.size() + ")");
            }
            handle.routed = true;
            if (stopped) throw new IOException("BluetoothOutput stopped during play");
            int written = player.write(samples, 0, count);
            if (written != count) throw new IOException("AudioTrack.write returned " + written + " != " + count);
        } finally {
            releaseRef(handle);
        }
    }

    @Override public void pause() {
        TrackHandle handle;
        synchronized (this) {
            handle = track;
            track = null;
        }
        if (handle != null) {
            try {
                handle.track.pause();
                handle.track.flush();
            } finally {
                releaseRef(handle);
            }
        }
    }

    void stop() {
        synchronized (this) {
            stopped = true;
        }
        BluetoothAapChannel aap = aapChannel;
        aapChannel = null;
        if (aap != null) aap.close();
        if (car != null) car.close();
        pause();
        BluetoothLink.shutdown(fd);
    }
}
