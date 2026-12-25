// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.MacAddress;
import android.os.Build;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** A single foreground BR/EDR inquiry, scoped to the guest's open socket. */
final class BluetoothInquiry extends BroadcastReceiver {
    private static final String TAG = "iDroidBluetooth";
    private final FileDescriptor fd;
    private final BluetoothDiscovery.AudioPeers<BluetoothDevice> audio;
    private final Map<BluetoothDevice, Integer> found = new HashMap<>();
    private final boolean observeAccessory;
    private volatile boolean started, stopped, finished;

    private BluetoothInquiry(FileDescriptor fd, BluetoothDiscovery.AudioPeers<BluetoothDevice> audio,
                             boolean observeAccessory) {
        this.fd = fd;
        this.audio = audio;
        this.observeAccessory = observeAccessory;
    }

    // Discovery occupies the shared radio. Skip when another discovery, a
    // Classic profile transition, or active Bluetooth media/voice audio is
    // running. Standby links (e.g. smartwatches on GATT/HFP or idle headsets)
    // do not block foreground discovery; they use a shorter coexistence window.
    // Never return the adapter's list of bonds or log device identifiers.
    static String busyReason(Context context, BluetoothAdapter adapter) {
        if (!adapter.isEnabled()) return "disabled";
        if (adapter.isDiscovering()) return "discovering";
        int a2dp = adapter.getProfileConnectionState(BluetoothProfile.A2DP);
        int headset = adapter.getProfileConnectionState(BluetoothProfile.HEADSET);
        if (a2dp == BluetoothProfile.STATE_CONNECTING || a2dp == BluetoothProfile.STATE_DISCONNECTING)
            return "a2dp_transition";
        if (headset == BluetoothProfile.STATE_CONNECTING || headset == BluetoothProfile.STATE_DISCONNECTING)
            return "headset_transition";
        AudioManager audio = context.getSystemService(AudioManager.class);
        if (audio == null) {
            if (a2dp == BluetoothProfile.STATE_CONNECTED || headset == BluetoothProfile.STATE_CONNECTED)
                return "audio_unavailable";
            return null;
        }
        if (bluetoothVoiceActive(audio, headset == BluetoothProfile.STATE_CONNECTED)) return "bt_voice";
        if (audio.isMusicActive()) {
            if (a2dp == BluetoothProfile.STATE_CONNECTED) return "a2dp_playing";
            if (hasLeAudioOutput(audio)) return "le_audio_playing";
        }
        return null;
    }

    static boolean idle(Context context, BluetoothAdapter adapter) {
        return busyReason(context, adapter) == null;
    }

    @SuppressWarnings("deprecation")
    private static boolean bluetoothVoiceActive(AudioManager audio, boolean headsetConnected) {
        if (Build.VERSION.SDK_INT >= 31) {
            AudioDeviceInfo comm = audio.getCommunicationDevice();
            if (comm != null) {
                int type = comm.getType();
                if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || type == AudioDeviceInfo.TYPE_BLE_HEADSET) return true;
            }
        }
        return headsetConnected && (audio.getMode() != AudioManager.MODE_NORMAL || audio.isBluetoothScoOn());
    }

    private static boolean hasLeAudioOutput(AudioManager audio) {
        if (Build.VERSION.SDK_INT < 31) return false;
        AudioDeviceInfo[] outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        if (outputs == null) return false;
        for (AudioDeviceInfo info : outputs) {
            int type = info.getType();
            if (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
                return true;
        }
        return false;
    }

    static boolean hasStandbyLinks(Context context, BluetoothAdapter adapter) {
        if (adapter.getProfileConnectionState(BluetoothProfile.A2DP) != BluetoothProfile.STATE_DISCONNECTED
                || adapter.getProfileConnectionState(BluetoothProfile.HEADSET) != BluetoothProfile.STATE_DISCONNECTED)
            return true;
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        if (manager != null && (!manager.getConnectedDevices(BluetoothProfile.GATT).isEmpty()
                || !manager.getConnectedDevices(BluetoothProfile.GATT_SERVER).isEmpty())) return true;
        if (Build.VERSION.SDK_INT >= 37) {
            for (BluetoothDevice device : adapter.getBondedDevices()) {
                if (device.isConnected(BluetoothDevice.TRANSPORT_BREDR)
                        || device.isConnected(BluetoothDevice.TRANSPORT_LE)) return true;
            }
        }
        return false;
    }

    static void scan(Context context, StructPollfd[] fds, BluetoothDiscovery inquiry,
                     BluetoothPairing pairing, long requested) throws ErrnoException {
        BluetoothAdapter adapter = BluetoothLink.adapter(context);
        if (adapter == null) return;
        BluetoothDiscovery.AudioPeers<BluetoothDevice> audio = pairing.audio;
        boolean observeAccessory = Build.VERSION.SDK_INT >= 36 && Kernel.carPlayBluetooth();
        BluetoothInquiry receiver = new BluetoothInquiry(fds[0].fd, audio, observeAccessory);
        if (Build.VERSION.SDK_INT >= 37 && adapter.getProfileConnectionState(BluetoothProfile.A2DP)
                == BluetoothProfile.STATE_CONNECTED) {
            BluetoothDevice routed = activeAudioOutput(context, adapter);
            if (routed != null) {
                // Keep the headset's original one-interval delay. The local
                // accessory and the routed headset have separate selection state.
                if (Os.poll(fds, 1280) != 0) return;
                BluetoothDevice device = activeAudioOutput(context, adapter);
                if (device != null) {
                    BluetoothClass cls = device.getBluetoothClass();
                    byte[] record = BluetoothDiscovery.accessory(MacAddress.fromString(device.getAddress()).toByteArray(),
                            deviceClass(cls), 0, device.getName());
                    if (record != null && write(fds, record)) audio.route(record, SystemClock.elapsedRealtime());
                    if (observeAccessory) receiver.awaitAccessory(fds, adapter, pairing, requested, BluetoothDiscovery.SCAN_MS);
                    return;
                }
            }
        }
        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothDevice.ACTION_NAME_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_CLASS_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        // The Bluetooth service can run outside the system UID. Require the
        // sender (not the panel) to hold the platform Bluetooth permission.
        context.registerReceiver(receiver, filter, Manifest.permission.BLUETOOTH_PRIVILEGED, null,
                Build.VERSION.SDK_INT >= 33 ? Context.RECEIVER_EXPORTED : 0);
        try {
            int scanMs = hasStandbyLinks(context, adapter)
                    ? BluetoothDiscovery.COEXIST_SCAN_MS : BluetoothDiscovery.SCAN_MS;
            String busy = busyReason(context, adapter);
            if (busy != null) {
                Log.i(TAG, "Classic discovery skipped: " + busy);
            } else if (!receiver.stopped && Os.poll(fds, 0) == 0) {
                receiver.started = inquiry.tryStart(SystemClock.elapsedRealtime(), adapter::startDiscovery);
                if (!receiver.started) Log.i(TAG, "Classic discovery skipped: rate_limited_or_refused");
            }
            // An existing link may prevent a radio inquiry. The accessory
            // socket can still arrive, including after ACTION_ACL_CONNECTED.
            if (observeAccessory) receiver.awaitAccessory(fds, adapter, pairing, requested, scanMs);
            else if (receiver.started) Os.poll(fds, scanMs);
        } finally {
            receiver.stopped = true;
            context.unregisterReceiver(receiver);
            receiver.cancelRadio(adapter);
        }
    }

    private static BluetoothDevice activeAudioOutput(Context context, BluetoothAdapter adapter) {
        BluetoothDevice device = BluetoothOutput.active(context, adapter);
        BluetoothClass cls = device == null ? null : device.getBluetoothClass();
        return cls != null && cls.getMajorDeviceClass() == BluetoothClass.Device.Major.AUDIO_VIDEO ? device : null;
    }

    private void cancelRadio(BluetoothAdapter adapter) {
        if (started && !finished) {
            started = false;
            adapter.cancelDiscovery();
        }
    }

    private static boolean write(StructPollfd[] fds, byte[] record) throws ErrnoException {
        try {
            return Os.poll(fds, 0) == 0 && Os.write(fds[0].fd, record, 0, record.length) == record.length;
        } catch (IOException ignored) {
            return false;
        }
    }

    private void awaitAccessory(StructPollfd[] fds, BluetoothAdapter adapter, BluetoothPairing pairing,
                                long requested, int radioMs) throws ErrnoException {
        for (;;) {
            long now = SystemClock.elapsedRealtime();
            if (stopped || (started && now - requested >= radioMs)) cancelRadio(adapter);
            int wait = BluetoothDiscovery.accessoryWait(requested, now);
            if (wait == 0) return;
            if (started && !stopped) wait = (int) Math.min(wait, Math.max(1, radioMs - (now - requested)));
            if (now - requested >= 1280) {
                BluetoothCarPlay.Candidate candidate = pairing.carCandidate();
                if (candidate != null) {
                    if (write(fds, candidate.record)) candidate.reported();
                    return;
                }
            }
            if (Os.poll(fds, wait) != 0) return;
        }
    }

    static int deviceClass(BluetoothClass cls) {
        int cod = cls.getDeviceClass();
        for (int bit = 1 << 13; bit < 1 << 24; bit <<= 1)
            if (cls.hasService(bit)) cod |= bit;
        return cod;
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (stopped) return;
        String action = intent.getAction();
        try {
            if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)
                    || BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                finished = BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action);
                stopped = true;
                if (!observeAccessory || BluetoothAdapter.ACTION_STATE_CHANGED.equals(action))
                    Os.shutdown(fd, OsConstants.SHUT_RDWR);
                return;
            }
            if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                // Ignore BLE-only ACL links (e.g. smartwatches or sensors reconnecting).
                if (intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
                        == BluetoothDevice.TRANSPORT_LE) return;
                stopped = true;
                if (!observeAccessory) Os.shutdown(fd, OsConstants.SHUT_RDWR);
                return;
            }
            if (BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_CONNECTION_STATE,
                        BluetoothAdapter.STATE_CONNECTED);
                if (state != BluetoothAdapter.STATE_CONNECTING && state != BluetoothAdapter.STATE_CONNECTED) return;
                BluetoothDevice peer = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                // Ignore LE-only profile connections so a smartwatch/sensor does not abort Classic discovery.
                if (peer != null && peer.getType() == BluetoothDevice.DEVICE_TYPE_LE) return;
                stopped = true;
                if (!observeAccessory) Os.shutdown(fd, OsConstants.SHUT_RDWR);
                return;
            }
            if (!started) return;
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (device == null) return;
            if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                // API 36.1+ reports the transport of this sighting.
                // Older versions only expose the remote's supported transports.
                int type = intent.getIntExtra(BluetoothDevice.EXTRA_DISCOVERY_RESULT_TYPE,
                        BluetoothDevice.DEVICE_TYPE_UNKNOWN);
                if (type == BluetoothDevice.DEVICE_TYPE_UNKNOWN) type = device.getType();
                if (type != BluetoothDevice.DEVICE_TYPE_CLASSIC && type != BluetoothDevice.DEVICE_TYPE_DUAL) return;
                // Unlike LE advertising, Classic Inquiry has no RSSI-unknown value.
                int signal = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE);
                if (signal < -127 || signal > 20) return;
                if (!found.containsKey(device) && found.size() < 255) found.put(device, signal);
            }
            // Late name/class updates may complete a sighting in this session.
            // A null value marks a result already sent.
            Integer rssi = found.get(device);
            if (rssi == null) return;
            String name = intent.getStringExtra(BluetoothDevice.EXTRA_NAME);
            if (name == null) name = device.getName();
            BluetoothClass cls = intent.getParcelableExtra(BluetoothDevice.EXTRA_CLASS);
            if (cls == null) cls = device.getBluetoothClass();
            if (cls == null || name == null) return;
            byte[] packet = BluetoothDiscovery.accessory(MacAddress.fromString(device.getAddress()).toByteArray(),
                    deviceClass(cls), rssi, name);
            if (packet != null && !stopped && Os.write(fd, packet, 0, packet.length) == packet.length) {
                found.put(device, null);
                audio.report(packet, device, SystemClock.elapsedRealtime());
            }
        } catch (ErrnoException | IOException | RuntimeException ignored) {
            // Permission revoked, late callback or full socket. Never log the device.
        }
    }
}
