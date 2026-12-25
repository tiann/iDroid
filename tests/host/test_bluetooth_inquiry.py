# SPDX-License-Identifier: GPL-3.0-or-later
"""Run the actual Classic inquiry on a simulated 24B156 clock, without a radio."""

from pathlib import Path
import subprocess
import tempfile
import unittest


PANEL = Path(__file__).resolve().parents[2] / "app/src/dev/idroid/panel"

STUBS = {
    "android.Manifest": 'public static class permission { public static final String BLUETOOTH_PRIVILEGED = ""; }',
    "android.os.Build": "public static class VERSION { public static int SDK_INT = 37; }",
    "android.os.SystemClock": "public static long now; public static long elapsedRealtime() { return now; }",
    "android.content.Context": """
        public static final int RECEIVER_EXPORTED = 1;
        public static BroadcastReceiver listener;
        public <T> T getSystemService(Class<T> type) {
            if (type == android.media.AudioManager.class) return type.cast(new android.media.AudioManager());
            return type.cast(new android.bluetooth.BluetoothManager());
        }
        public void registerReceiver(BroadcastReceiver r, IntentFilter f, String p, Object h, int flags) { listener=r; }
        public void unregisterReceiver(BroadcastReceiver r) { listener=null; }
    """,
    "android.util.Log": """
        public static String last;
        public static int i(String tag, String msg) { last = msg; return 0; }
        public static int w(String tag, String msg) { last = msg; return 0; }
    """,
    "android.media.AudioDeviceInfo": """
        public static final int TYPE_BLUETOOTH_SCO = 7, TYPE_BLE_HEADSET = 26, TYPE_BLE_SPEAKER = 27;
        private final int type;
        public AudioDeviceInfo(int type) { this.type = type; }
        public int getType() { return type; }
    """,
    "android.media.AudioManager": """
        public static final int MODE_NORMAL = 0, MODE_IN_CALL = 2, GET_DEVICES_OUTPUTS = 2;
        public static boolean musicActive, scoOn;
        public static int mode = MODE_NORMAL;
        public static AudioDeviceInfo commDevice;
        public static AudioDeviceInfo[] outputs = new AudioDeviceInfo[0];
        public boolean isMusicActive() { return musicActive; }
        public int getMode() { return mode; }
        public boolean isBluetoothScoOn() { return scoOn; }
        public AudioDeviceInfo getCommunicationDevice() { return commDevice; }
        public AudioDeviceInfo[] getDevices(int flags) { return outputs; }
    """,
    "android.content.BroadcastReceiver": "public void onReceive(Context c, Intent i) {}",
    "android.content.Intent": """
        public static String action = android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED;
        public static int transport = android.bluetooth.BluetoothDevice.TRANSPORT_BREDR;
        public static int connState = android.bluetooth.BluetoothAdapter.STATE_CONNECTED;
        public static android.bluetooth.BluetoothDevice extraDevice;
        public String getAction() { return action; }
        public <T> T getParcelableExtra(String name) {
            if (android.bluetooth.BluetoothDevice.EXTRA_DEVICE.equals(name)) return (T) extraDevice;
            return null;
        }
        public String getStringExtra(String name) { return null; }
        public int getIntExtra(String name, int fallback) {
            if (android.bluetooth.BluetoothDevice.EXTRA_TRANSPORT.equals(name)) return transport;
            if (android.bluetooth.BluetoothAdapter.EXTRA_CONNECTION_STATE.equals(name)) return connState;
            return fallback;
        }
        public short getShortExtra(String name, short fallback) { return fallback; }
    """,
    "android.content.IntentFilter": "public IntentFilter(String action) {} public void addAction(String action) {}",
    "android.bluetooth.BluetoothManager": """
        public static boolean gattConnected;
        public java.util.List<BluetoothDevice> getConnectedDevices(int p) {
            return gattConnected && p == BluetoothProfile.GATT
                    ? java.util.Collections.singletonList(new BluetoothDevice())
                    : java.util.Collections.emptyList();
        }
    """,
    "android.bluetooth.BluetoothProfile": """
        public static final int A2DP=2, HEADSET=1, GATT=7, GATT_SERVER=8,
            STATE_DISCONNECTED=0, STATE_CONNECTING=1, STATE_CONNECTED=2, STATE_DISCONNECTING=3;
    """,
    "android.bluetooth.BluetoothAdapter": """
        public static final String ACTION_CONNECTION_STATE_CHANGED="changed", ACTION_DISCOVERY_FINISHED="finished",
            ACTION_STATE_CHANGED="state", EXTRA_CONNECTION_STATE="conn_state";
        public static final int STATE_CONNECTING=1, STATE_CONNECTED=2;
        public static int connected, connectedState = 2;
        public static boolean bondedConnected;
        public static long started, cancelled;
        public boolean isEnabled() { return true; }
        public int getProfileConnectionState(int profile) { return profile == connected ? connectedState : 0; }
        public java.util.Set<BluetoothDevice> getBondedDevices() {
            return bondedConnected
                    ? java.util.Collections.singleton(new BluetoothDevice())
                    : java.util.Collections.emptySet();
        }
        public boolean isDiscovering() { return false; }
        public boolean startDiscovery() { started = android.os.SystemClock.now; return true; }
        public void cancelDiscovery() { cancelled = android.os.SystemClock.now; }
    """,
    "android.bluetooth.BluetoothDevice": """
        public static final int TRANSPORT_AUTO=0, TRANSPORT_BREDR=1, TRANSPORT_LE=2,
            DEVICE_TYPE_UNKNOWN=0, DEVICE_TYPE_CLASSIC=1, DEVICE_TYPE_LE=2, DEVICE_TYPE_DUAL=3;
        public static final String ACTION_FOUND="found", ACTION_NAME_CHANGED="name", ACTION_CLASS_CHANGED="class",
            ACTION_ACL_CONNECTED="acl", EXTRA_DEVICE="device", EXTRA_DISCOVERY_RESULT_TYPE="type", EXTRA_RSSI="rssi",
            EXTRA_NAME="name", EXTRA_CLASS="class", EXTRA_TRANSPORT="transport";
        public int deviceType = DEVICE_TYPE_CLASSIC;
        public BluetoothDevice() {}
        public BluetoothDevice(int type) { this.deviceType = type; }
        public boolean isConnected(int transport) { return BluetoothAdapter.bondedConnected; }
        public BluetoothClass getBluetoothClass() { return new BluetoothClass(); }
        public String getName() { return "test"; }
        public String getAddress() { return ""; }
        public int getType() { return deviceType; }
    """,
    "android.bluetooth.BluetoothClass": """
        public static class Device { public static class Major { public static final int AUDIO_VIDEO=1024; } }
        public int getMajorDeviceClass() { return Device.Major.AUDIO_VIDEO; }
        public int getDeviceClass() { return Device.Major.AUDIO_VIDEO; }
        public boolean hasService(int bit) { return false; }
    """,
    "android.net.MacAddress": """
        public static MacAddress fromString(String value) { return new MacAddress(); }
        public byte[] toByteArray() { return new byte[6]; }
    """,
    "android.system.ErrnoException": "",
    "android.system.StructPollfd": "public java.io.FileDescriptor fd = new java.io.FileDescriptor();",
    "android.system.OsConstants": "public static final int SHUT_RDWR=2;",
    "android.system.Os": """
        public static boolean shortWrite, acl, ended;
        public static long written;
        public static int poll(StructPollfd[] fds, int timeout) throws ErrnoException {
            android.os.SystemClock.now += timeout;
            if (acl && android.os.SystemClock.now >= 2000) {
                acl = false;
                android.content.Context.listener.onReceive(null, new android.content.Intent());
            }
            return ended || android.os.SystemClock.now >= deadline ? 1 : 0;
        }
        public static long deadline = 5120;
        public static void shutdown(java.io.FileDescriptor fd, int how) throws ErrnoException { ended=true; }
        public static int write(java.io.FileDescriptor fd, byte[] b, int offset, int size)
                throws java.io.IOException, ErrnoException {
            written = android.os.SystemClock.now;
            return shortWrite ? size-1 : size;
        }
    """,
    "dev.idroid.panel.Kernel": """
        static boolean carPlay = true;
        static boolean carPlayBluetooth() { return carPlay; }
    """,
    "dev.idroid.panel.BluetoothLink": """
        static android.bluetooth.BluetoothAdapter adapter(android.content.Context c) {
            return new android.bluetooth.BluetoothAdapter();
        }
    """,
    "dev.idroid.panel.BluetoothOutput": """
        static boolean hasActive = true;
        static int activeCallsLeft = -1;
        static android.bluetooth.BluetoothDevice active(android.content.Context c, android.bluetooth.BluetoothAdapter a) {
            if (activeCallsLeft >= 0) {
                if (activeCallsLeft == 0) return null;
                --activeCallsLeft;
            }
            return hasActive ? new android.bluetooth.BluetoothDevice() : null;
        }
    """,
    "dev.idroid.panel.BluetoothCarPlay": """
        static class Candidate {
            byte[] record = new byte[14];
            boolean sent;
            void reported() { sent=true; }
        }
    """,
    "dev.idroid.panel.BluetoothPairing": """
        BluetoothDiscovery.AudioPeers<android.bluetooth.BluetoothDevice> audio = new BluetoothDiscovery.AudioPeers<>();
        BluetoothCarPlay.Candidate candidate;
        BluetoothCarPlay.Candidate carCandidate() { return android.os.SystemClock.now >= 3100 ? candidate : null; }
    """,
}

DRIVER = """package dev.idroid.panel;
import android.bluetooth.*;
import android.content.Context;
import android.content.Intent;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.SystemClock;
import android.system.*;
import android.util.Log;

public class InquiryReplay {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void resetAudio() {
        AudioManager.musicActive = AudioManager.scoOn = false;
        AudioManager.mode = AudioManager.MODE_NORMAL;
        AudioManager.commDevice = null;
        AudioManager.outputs = new AudioDeviceInfo[0];
        BluetoothManager.gattConnected = false;
        BluetoothAdapter.bondedConnected = false;
        BluetoothAdapter.connectedState = BluetoothProfile.STATE_CONNECTED;
        BluetoothOutput.hasActive = true;
        BluetoothOutput.activeCallsLeft = -1;
        Kernel.carPlay = true;
        Intent.action = BluetoothDevice.ACTION_ACL_CONNECTED;
        Intent.transport = BluetoothDevice.TRANSPORT_BREDR;
        Intent.connState = BluetoothAdapter.STATE_CONNECTED;
        Intent.extraDevice = null;
        Os.deadline = 5120;
        Log.last = null;
    }
    private static void scan(int profile, boolean car, boolean shortWrite, boolean expectStart) throws Exception {
        SystemClock.now = 350; // BluetoothLink's debounce
        BluetoothAdapter.connected = profile;
        BluetoothAdapter.started = BluetoothAdapter.cancelled = Os.written = -1;
        Os.shortWrite = shortWrite;
        Os.ended = false;
        Os.acl = car && profile == 0;
        BluetoothPairing pairing = new BluetoothPairing();
        if (car) pairing.candidate = new BluetoothCarPlay.Candidate();
        BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()}, new BluetoothDiscovery(), pairing, 0);
        check(Context.listener == null);
        check(BluetoothAdapter.started == (expectStart ? 350 : -1));
        if (car) {
            check(Os.written >= 3100 && Os.written < 5120);
            check(pairing.candidate.sent != shortWrite);
            if (profile == 0) check(BluetoothAdapter.cancelled < 3100);
        } else if (android.os.Build.VERSION.SDK_INT >= 37 && profile == BluetoothProfile.A2DP
                && BluetoothOutput.hasActive) {
            check(Os.written == 350 + 1280);
        } else if (expectStart) {
            check(Os.written == -1 && BluetoothAdapter.cancelled >= 5120);
        }
    }
    public static void main(String[] args) throws Exception {
        // Baseline idle and API 37 A2DP active-route handoff
        resetAudio();
        scan(0, false, false, true);
        scan(BluetoothProfile.A2DP, false, false, false);

        // Standby smartwatch (GATT + standby HFP + bonded ACL) on API 37:
        // discovery must run (not skipped) and cap radio time to COEXIST_SCAN_MS (6 s).
        resetAudio();
        BluetoothManager.gattConnected = true;
        BluetoothAdapter.bondedConnected = true;
        Os.deadline = 10_000;
        scan(BluetoothProfile.HEADSET, false, false, true);
        check(BluetoothAdapter.cancelled == 6000 || BluetoothAdapter.cancelled == 6350);
        check(Log.last == null);

        // Active HFP voice call blocks discovery and logs a privacy-safe category.
        resetAudio();
        AudioManager.mode = AudioManager.MODE_IN_CALL;
        scan(BluetoothProfile.HEADSET, false, false, false);
        check("Classic discovery skipped: bt_voice".equals(Log.last));

        // Active Bluetooth SCO communication device blocks discovery even in MODE_NORMAL.
        resetAudio();
        AudioManager.commDevice = new AudioDeviceInfo(AudioDeviceInfo.TYPE_BLUETOOTH_SCO);
        scan(BluetoothProfile.HEADSET, false, false, false);
        check("Classic discovery skipped: bt_voice".equals(Log.last));

        // Active LE Audio call (TYPE_BLE_HEADSET) with NO Classic profiles connected must block discovery.
        resetAudio();
        BluetoothManager.gattConnected = true;
        AudioManager.commDevice = new AudioDeviceInfo(AudioDeviceInfo.TYPE_BLE_HEADSET);
        scan(0, false, false, false);
        check("Classic discovery skipped: bt_voice".equals(Log.last));

        // Active LE Audio media playback with NO Classic profiles connected must block discovery.
        resetAudio();
        BluetoothManager.gattConnected = true;
        AudioManager.musicActive = true;
        AudioManager.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(AudioDeviceInfo.TYPE_BLE_HEADSET)};
        scan(0, false, false, false);
        check("Classic discovery skipped: le_audio_playing".equals(Log.last));

        // API 37 with connected A2DP but NO usable routed output (active() == null) and idle media
        // must fall through to bounded Classic discovery instead of returning empty.
        resetAudio();
        BluetoothOutput.hasActive = false;
        Os.deadline = 10_000;
        scan(BluetoothProfile.A2DP, false, false, true);
        check(BluetoothAdapter.cancelled == 6000);
        check(Log.last == null);

        // API 37 with connected A2DP whose route disappears during the 1.28 s handoff delay
        // must fall through to Classic discovery instead of returning empty.
        resetAudio();
        BluetoothOutput.activeCallsLeft = 1;
        Os.deadline = 10_000;
        SystemClock.now = 350;
        BluetoothAdapter.connected = BluetoothProfile.A2DP;
        BluetoothAdapter.started = BluetoothAdapter.cancelled = Os.written = -1;
        Os.ended = false;
        Os.acl = false;
        BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()},
                new BluetoothDiscovery(), new BluetoothPairing(), 0);
        check(Os.written == -1);
        check(BluetoothAdapter.started == 350 + 1280);
        check(BluetoothAdapter.cancelled == 6000);
        check(Log.last == null);

        // Non-CarPlay direct poll path with standby link caps at COEXIST_SCAN_MS (6 s).
        resetAudio();
        Kernel.carPlay = false;
        BluetoothManager.gattConnected = true;
        Os.deadline = 10_000;
        SystemClock.now = 350;
        BluetoothAdapter.connected = 0;
        BluetoothAdapter.started = BluetoothAdapter.cancelled = -1;
        Os.ended = false;
        Os.acl = false;
        BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()},
                new BluetoothDiscovery(), new BluetoothPairing(), 0);
        check(BluetoothAdapter.started == 350);
        check(BluetoothAdapter.cancelled == 6350);

        // API 36 CarPlay + standby vs active A2DP/HFP
        android.os.Build.VERSION.SDK_INT = 36;
        resetAudio();
        scan(0, true, false, true);
        // Active HFP call with CarPlay accessory still delivers accessory without radio scan
        resetAudio();
        AudioManager.mode = AudioManager.MODE_IN_CALL;
        scan(BluetoothProfile.HEADSET, true, false, false);
        scan(BluetoothProfile.HEADSET, true, true, false);
        // Standby A2DP (not playing) allows discovery; playing A2DP skips and logs reason
        resetAudio();
        scan(BluetoothProfile.A2DP, false, false, true);
        resetAudio();
        AudioManager.musicActive = true;
        scan(BluetoothProfile.A2DP, false, false, false);
        check("Classic discovery skipped: a2dp_playing".equals(Log.last));

        // Mid-scan BLE ACL connect must NOT cancel Classic discovery.
        resetAudio();
        Intent.transport = BluetoothDevice.TRANSPORT_LE;
        SystemClock.now = 350;
        BluetoothAdapter.connected = 0;
        BluetoothAdapter.started = BluetoothAdapter.cancelled = -1;
        Os.ended = false;
        Os.acl = true;
        BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()},
                new BluetoothDiscovery(), new BluetoothPairing(), 0);
        check(BluetoothAdapter.started == 350);
        check(BluetoothAdapter.cancelled >= 5120);

        // Mid-scan LE-only ACTION_CONNECTION_STATE_CHANGED must NOT cancel Classic discovery.
        resetAudio();
        Intent.action = BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED;
        Intent.connState = BluetoothAdapter.STATE_CONNECTED;
        Intent.extraDevice = new BluetoothDevice(BluetoothDevice.DEVICE_TYPE_LE);
        SystemClock.now = 350;
        BluetoothAdapter.connected = 0;
        BluetoothAdapter.started = BluetoothAdapter.cancelled = -1;
        Os.ended = false;
        Os.acl = true;
        BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()},
                new BluetoothDiscovery(), new BluetoothPairing(), 0);
        check(BluetoothAdapter.started == 350);
        check(BluetoothAdapter.cancelled >= 5120);
    }
}
"""


class BluetoothInquiryTest(unittest.TestCase):
    def test_guest_deadline(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            for qualified, body in STUBS.items():
                package, name = qualified.rsplit(".", 1)
                base = " extends Exception" if name == "ErrnoException" else ""
                (folder / (name + ".java")).write_text(f"package {package}; public class {name}{base} {{{body}}}\n")
            (folder / "InquiryReplay.java").write_text(DRIVER)
            sources = [PANEL / "BluetoothDiscovery.java", PANEL / "BluetoothInquiry.java"]
            subprocess.run(["javac", "--release", "8", "-Xlint:-options", "-d", tmp,
                            *folder.glob("*.java"), *sources], check=True)
            subprocess.run(["java", "-cp", tmp, "dev.idroid.panel.InquiryReplay"], check=True, timeout=15)
