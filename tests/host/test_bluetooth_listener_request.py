# SPDX-License-Identifier: GPL-3.0-or-later
"""A guest 'J' request starts the CarPlay listener with no Inquiry, and is refused when closed."""

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
PANEL = ROOT / "app" / "src" / "dev" / "idroid" / "panel"

STUBS = {
    "android.Manifest": """
        public static final class permission {
            public static final String BLUETOOTH_PRIVILEGED = "p";
            public static final String BLUETOOTH_CONNECT = "c";
            public static final String BLUETOOTH_SCAN = "s";
        }
    """,
    "android.content.pm.PackageManager": """
        public static final int PERMISSION_GRANTED = 0;
        public static final String FEATURE_BLUETOOTH = "bt";
        public static final String FEATURE_BLUETOOTH_LE = "btle";
        public boolean hasSystemFeature(String f) { return true; }
    """,
    "android.os.Build": """
        public static final class VERSION { public static int SDK_INT = 36; }
    """,
    "android.os.Process": """
        public static int myUid() { return 1000; }
    """,
    "android.os.SystemClock": """
        public static long now = 1000L;
        public static long elapsedRealtime() { return now; }
    """,
    "android.util.Log": """
        public static String last;
        public static final java.util.List<String> seen = new java.util.ArrayList<>();
        public static int i(String t, String m) { last = m; seen.add(m); return 0; }
        public static int w(String t, String m) { last = m; seen.add(m); return 0; }
        public static int w(String t, String m, Throwable x) { last = m; seen.add(m); return 0; }
        public static boolean said(String part) {
            for (String m : seen) if (m != null && m.contains(part)) return true;
            return false;
        }
    """,
    "android.os.ParcelUuid": """
        public final java.util.UUID uuid;
        public ParcelUuid(java.util.UUID u) { uuid = u; }
        public java.util.UUID getUuid() { return uuid; }
    """,
    "android.content.Context": """
        public static final int RECEIVER_EXPORTED = 2;
        public java.util.Map<String, Object> services = new java.util.HashMap<>();
        public java.io.File files = new java.io.File("/tmp");
        public int checkSelfPermission(String p) { return 0; }
        public android.content.pm.PackageManager getPackageManager() { return new android.content.pm.PackageManager(); }
        public java.io.File getFilesDir() { return files; }
        public <T> T getSystemService(Class<T> t) {
            Object o = services.get(t.getName());
            if (o == null && t == android.bluetooth.BluetoothManager.class) o = new android.bluetooth.BluetoothManager();
            return t.cast(o);
        }
        public android.content.Intent registerReceiver(android.content.BroadcastReceiver r, android.content.IntentFilter f,
                String p, android.os.Handler h, int flags) { return null; }
        public void unregisterReceiver(android.content.BroadcastReceiver r) {}
    """,
    "android.content.BroadcastReceiver": """
        public void onReceive(Context c, android.content.Intent i) {}
    """,
    "android.content.Intent": """
        public final String action;
        public Intent(String a) { action = a; }
        public Intent putExtra(String k, int v) { return this; }
        public String getAction() { return action; }
        public <T> T getParcelableExtra(String k) { return null; }
        public int getIntExtra(String k, int d) { return d; }
        public boolean getBooleanExtra(String k, boolean d) { return d; }
    """,
    "android.content.IntentFilter": """
        public IntentFilter(String a) {}
        public void addAction(String a) {}
    """,
    "android.os.Handler": """
        public Handler() {}
        public Handler(android.os.Looper l) {}
        public boolean post(Runnable r) { r.run(); return true; }
        public boolean postDelayed(Runnable r, long d) { return true; }
        public void removeCallbacks(Runnable r) {}
    """,
    "android.os.Looper": """
        public static Looper getMainLooper() { return new Looper(); }
        public android.os.MessageQueue getQueue() { return new android.os.MessageQueue(); }
    """,
    "android.os.MessageQueue": """
        public interface OnFileDescriptorEventListener {
            int EVENT_INPUT = 1;
            int onFileDescriptorEvents(java.io.FileDescriptor fd, int events);
        }
        public void addOnFileDescriptorEventListener(java.io.FileDescriptor fd, int e, OnFileDescriptorEventListener l) {}
        public void removeOnFileDescriptorEventListener(OnFileDescriptorEventListener l) {}
    """,
    "android.app.Activity": """
        public android.content.pm.PackageManager getPackageManager() { return new android.content.pm.PackageManager(); }
        public boolean windowFocus = true;
        public boolean hasWindowFocus() { return windowFocus; }
        public void runOnUiThread(Runnable r) { r.run(); }
        public android.os.Looper getMainLooper() { return android.os.Looper.getMainLooper(); }
        public android.content.Intent registerReceiver(android.content.BroadcastReceiver r, android.content.IntentFilter f,
                String p, android.os.Handler h, int flags) { return null; }
        public void unregisterReceiver(android.content.BroadcastReceiver r) {}
        public int checkSelfPermission(String p) { return 0; }
        public android.content.Context getApplicationContext() { return this; }
        public void startActivityForResult(android.content.Intent i, int c) {}
        public void requestPermissions(String[] p, int c) {}
    """,
    "android.system.ErrnoException": """
        public final int errno;
        public ErrnoException(String m, int e) { super(m); errno = e; }
    """,
    "android.system.OsConstants": """
        public static final int ENOENT = 2;
        public static final int F_SETFL = 4;
        public static final int O_NONBLOCK = 2048;
        public static final int POLLIN = 1;
        public static final int SHUT_RDWR = 2;
        public static final int S_IFSOCK = 49152;
        public static boolean S_ISSOCK(int m) { return (m & 61440) == S_IFSOCK; }
    """,
    "android.system.StructStat": """
        public int st_mode, st_uid, st_dev;
    """,
    "android.system.StructPollfd": """
        public java.io.FileDescriptor fd;
        public short events, revents;
    """,
    "android.system.Os": """
        // One ready descriptor, and a 'J' request on it: the panel's accept path in one call.
        // One ready descriptor for the wait, and nothing pending afterwards: the panel reads
        // one request and then checks that no more data is queued.
        public static int poll(StructPollfd[] f, int t) throws ErrnoException {
            if (t == 0) return 0;
            if (f != null) for (StructPollfd p : f) if (p != null) p.revents = (short) 1;
            return 1;
        }
        public static int read(java.io.FileDescriptor fd, byte[] b, int o, int l) throws ErrnoException, java.io.IOException {
            if (b != null && l > 0) { b[o] = 'J'; return 1; }
            return 0;
        }
        public static int write(java.io.FileDescriptor fd, byte[] b, int o, int l) throws ErrnoException, java.io.IOException { return l; }
        public static StructStat lstat(String p) throws ErrnoException { throw new ErrnoException("missing", 2); }
        public static int fcntlInt(java.io.FileDescriptor fd, int cmd, int arg) throws ErrnoException { return 0; }
        public static void shutdown(java.io.FileDescriptor fd, int how) throws ErrnoException {}
    """,
    "android.net.LocalSocketAddress": """
        public enum Namespace { FILESYSTEM, ABSTRACT }
        public LocalSocketAddress(String n, Namespace s) {}
    """,
    "android.net.Credentials": """
        public int getUid() { return 1000; }
    """,
    "android.net.LocalSocket": """
        public static final int SOCKET_SEQPACKET = 5;
        public final java.io.FileDescriptor fd = new java.io.FileDescriptor();
        public volatile boolean closed;
        public boolean started, transferred;
        public String message = "J";
        public LocalSocket() {}
        public LocalSocket(int type) {}
        public void bind(LocalSocketAddress a) throws java.io.IOException {}
        public java.io.FileDescriptor getFileDescriptor() { return fd; }
        public android.net.Credentials getPeerCredentials() { return new android.net.Credentials(); }
        public void close() throws java.io.IOException { closed = true; }
    """,
    "android.net.LocalServerSocket": """
        public LocalServerSocket(java.io.FileDescriptor fd) throws java.io.IOException {}
        public android.net.LocalSocket accept() throws java.io.IOException { throw new java.io.IOException("closed"); }
        public void close() throws java.io.IOException {}
    """,
    "android.net.MacAddress": """
        public final byte[] b = new byte[6];
        public static MacAddress fromString(String s) { return new MacAddress(); }
        public byte[] toByteArray() { return b; }
    """,
    "android.bluetooth.BluetoothClass": """
        public static final class Device {
            public static final class Major { public static final int AUDIO_VIDEO = 1024; }
        }
        public int getMajorDeviceClass() { return 0; }
    """,
    "android.bluetooth.BluetoothProfile": """
        public static final int A2DP = 2;
        public static final int STATE_CONNECTED = 2;
    """,
    "android.bluetooth.BluetoothManager": """
        public android.bluetooth.BluetoothAdapter getAdapter() { return new android.bluetooth.BluetoothAdapter(); }
    """,
    "android.bluetooth.BluetoothAdapter": """
        public static final String ACTION_DISCOVERY_FINISHED = "df";
        public static final String ACTION_STATE_CHANGED = "sc";
        public static final String ACTION_CONNECTION_STATE_CHANGED = "cs";
        public static boolean enabled = true;
        public static int server = 0;
        public boolean isEnabled() { return enabled; }
        public boolean startDiscovery() { return true; }
        public boolean cancelDiscovery() { return true; }
        public boolean isDiscovering() { return false; }
        public int getProfileConnectionState(int p) { return 0; }
        public android.bluetooth.le.BluetoothLeScanner getBluetoothLeScanner() { return new android.bluetooth.le.BluetoothLeScanner(); }
        public android.bluetooth.BluetoothDevice getRemoteDevice(String a) { return new android.bluetooth.BluetoothDevice(); }
        public android.bluetooth.BluetoothServerSocket listenUsingRfcommWithServiceRecord(String n, java.util.UUID u) {
            ++server;
            return new android.bluetooth.BluetoothServerSocket();
        }
    """,
    "android.bluetooth.BluetoothDevice": """
        public static final String ACTION_FOUND = "f";
        public static final String ACTION_NAME_CHANGED = "n";
        public static final String ACTION_CLASS_CHANGED = "c";
        public static final String ACTION_ACL_CONNECTED = "ac";
        public static final String ACTION_ACL_DISCONNECTED = "ad";
        public static final String ACTION_ENCRYPTION_CHANGE = "e";
        public static final String EXTRA_DEVICE = "d";
        public static final String EXTRA_NAME = "nm";
        public static final String EXTRA_CLASS = "cl";
        public static final String EXTRA_RSSI = "r";
        public static final String EXTRA_TRANSPORT = "t";
        public static final String EXTRA_ENCRYPTION_ENABLED = "ee";
        public static final String EXTRA_ENCRYPTION_STATUS = "es";
        public static final String EXTRA_KEY_SIZE = "ks";
        public static final int TRANSPORT_AUTO = 0;
        public static final int TRANSPORT_BREDR = 1;
        public String address = "01:02:03:04:05:06";
        public String getName() { return "Headset"; }
        public String getAddress() { return address; }
        public int getAddressType() { return 0; }
        public android.bluetooth.BluetoothClass getBluetoothClass() { return new android.bluetooth.BluetoothClass(); }
        public android.bluetooth.BluetoothSocket createRfcommSocketToServiceRecord(java.util.UUID u) { return new android.bluetooth.BluetoothSocket(); }
    """,
    "android.bluetooth.BluetoothSocket": """
        public android.bluetooth.BluetoothDevice getRemoteDevice() { return new android.bluetooth.BluetoothDevice(); }
        public java.io.FileDescriptor getFileDescriptor() { return new java.io.FileDescriptor(); }
        public void close() throws java.io.IOException {}
    """,
    "android.bluetooth.BluetoothServerSocket": """
        public volatile boolean closed;
        public android.bluetooth.BluetoothSocket accept() throws java.io.IOException {
            try { Thread.sleep(2000); } catch (InterruptedException e) { }
            return null;
        }
        public java.io.FileDescriptor getFileDescriptor() { return new java.io.FileDescriptor(); }
        public void close() throws java.io.IOException { closed = true; }
    """,
    "android.bluetooth.le.BluetoothLeScanner": """
        public void startScan(ScanCallback callback) {}
        public void stopScan(ScanCallback callback) {}
    """,
    "android.bluetooth.le.ScanSettings": """
        public static final class Builder {
            public Builder setScanMode(int m) { return this; }
            public ScanSettings build() { return new ScanSettings(); }
        }
    """,
    "android.bluetooth.le.ScanCallback": """
        public void onScanResult(int type, ScanResult result) {}
        public void onScanFailed(int error) {}
    """,
    "android.bluetooth.le.ScanRecord": """
        public java.util.List<android.os.ParcelUuid> getServiceUuids() { return null; }
        public byte[] getBytes() { return new byte[] {2, 1, 6}; }
    """,
    "android.bluetooth.le.ScanResult": """
        public android.bluetooth.BluetoothDevice getDevice() { return new android.bluetooth.BluetoothDevice(); }
        public android.bluetooth.le.ScanRecord getScanRecord() { return new android.bluetooth.le.ScanRecord(); }
        public boolean isConnectable() { return true; }
        public int getRssi() { return -50; }
    """,
    "dev.idroid.panel.Device": """
        static final Device PHONE = new Device();
        static Device current(android.content.Context c) { return PHONE; }
        boolean iphone() { return true; }
        boolean latest() { return true; }
        java.io.File home(android.content.Context c) { return new java.io.File("/tmp"); }
    """,
    "dev.idroid.panel.HomeReady": """
        static boolean isSince(android.content.Context c, long t) { return true; }
    """,
    "dev.idroid.panel.Kernel": """
        static boolean carPlay = true;
        static boolean carPlayBluetooth() { return carPlay; }
        static int generation() { return 1; }
    """,
    "dev.idroid.panel.BluetoothInquiry": """
        static boolean idle(android.content.Context c, android.bluetooth.BluetoothAdapter a) { return true; }
        static String scan(android.content.Context c, android.system.StructPollfd[] f,
                BluetoothDiscovery d, BluetoothPairing p, long r) { return null; }
        static int deviceClass(android.bluetooth.BluetoothClass c) { return 0; }
    """,
    "dev.idroid.panel.BluetoothOutput": """
        static android.bluetooth.BluetoothDevice active(android.content.Context c, android.bluetooth.BluetoothAdapter a) { return null; }
    """,
    "dev.idroid.panel.BluetoothPairing": """
        static int started;
        static boolean focused = true;
        final BluetoothDiscovery.AudioPeers<android.bluetooth.BluetoothDevice> audio =
                new BluetoothDiscovery.AudioPeers<>();
        BluetoothPairing(android.app.Activity a) {}
        void focus(boolean f) { focused = f; }
        void startCarInquiry(android.net.LocalSocket s) { ++started; }
        void stopCarInquiry() {}
        void request(android.net.LocalSocket s) {}
        void select(android.net.LocalSocket s, byte[] b, long t) {}
        boolean canAcceptCar() { return true; }
    """,
    "dev.idroid.panel.BluetoothAttributes": """
        static boolean custom(java.util.UUID u) { return true; }
    """,
    "dev.idroid.panel.BluetoothGattClient": """
        BluetoothGattClient(java.io.FileDescriptor fd, java.util.List<android.os.ParcelUuid> s) {}
        void run(android.content.Context c, android.bluetooth.BluetoothDevice d, android.system.StructPollfd[] f)
                throws android.system.ErrnoException {}
    """,
}

DRIVER = """
package dev.idroid.panel;

import android.app.Activity;

public final class ListenerRequestTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    public static void main(String[] args) throws Exception {
        Activity act = new Activity();
        BluetoothPairing pairing = new BluetoothPairing(act);
        pairing.focus(true);
        BluetoothLink link = BluetoothLink.open(act, () -> { }, () -> { }, pairing);
        check(link != null, "link must open");

        // 1. A 'J' request with no Inquiry running starts the Wireless iAP listener.
        android.net.LocalSocket request = new android.net.LocalSocket();
        check(link.handle(request), "a CarPlay listener request with no inquiry must be accepted");
        check(android.util.Log.said("CarPlay listener request accepted"),
                "expected an accepted request, saw: " + android.util.Log.seen);
        check(BluetoothPairing.started == 1, "the accepted request must reach startCarInquiry");
        check(!request.closed, "the accepted controller must stay open");

        // 2. The same request is refused when the CarPlay link is off.
        Kernel.carPlay = false;
        android.net.LocalSocket refused = new android.net.LocalSocket();
        check(!link.handle(refused), "a request with the CarPlay link off must be refused");
        check(BluetoothPairing.started == 1, "no listener may start");
        Kernel.carPlay = true;

        // 3. And refused once the panel is closed.
        link.close();
        android.net.LocalSocket late = new android.net.LocalSocket();
        check(!link.handle(late), "a request to a closed panel must be refused");
        check(BluetoothPairing.started == 1, "no listener may start");
        System.out.println("CarPlay listener request: ok");
    }
}
"""


class ListenerRequestTest(unittest.TestCase):
    def test_request_without_inquiry(self):
        javac = shutil.which("javac")
        java = shutil.which("java")
        self.assertIsNotNone(javac, "javac not found")
        self.assertIsNotNone(java, "java not found")
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "src"
            base = {
                "Activity": " extends android.content.Context",
                "ErrnoException": " extends Exception",
                "LocalSocket": " implements java.io.Closeable",
                "LocalServerSocket": " implements java.io.Closeable",
                "BluetoothSocket": " implements java.io.Closeable",
                "BluetoothServerSocket": " implements java.io.Closeable",
            }
            for qualified, body in STUBS.items():
                package, name = qualified.rsplit(".", 1)
                target = folder / package.replace(".", "/")
                target.mkdir(parents=True, exist_ok=True)
                (target / (name + ".java")).write_text(
                    f"package {package}; public class {name}{base.get(name, '')} {{{body}}}\n",
                    encoding="utf-8")
            panel = folder / "dev" / "idroid" / "panel"
            (panel / "ListenerRequestTest.java").write_text(DRIVER, encoding="utf-8")
            classes = Path(tmp) / "classes"
            classes.mkdir()
            subprocess.run([javac, "--release", "8", "-encoding", "UTF-8", "-Xlint:-options", "-nowarn",
                            "-d", str(classes), *folder.rglob("*.java"),
                            str(PANEL / "BluetoothLink.java"),
                            str(PANEL / "BluetoothDiscovery.java")], check=True)
            done = subprocess.run([java, "-cp", str(classes), "dev.idroid.panel.ListenerRequestTest"],
                                  timeout=20, capture_output=True, text=True)
            self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
            self.assertIn("CarPlay listener request: ok", done.stdout)


if __name__ == "__main__":
    unittest.main()
