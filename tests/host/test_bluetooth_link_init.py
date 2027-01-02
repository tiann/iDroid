# SPDX-License-Identifier: GPL-3.0-or-later

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
BT_LINK = ROOT / "app/src/dev/idroid/panel/BluetoothLink.java"
BT_DISCOVERY = ROOT / "app/src/dev/idroid/panel/BluetoothDiscovery.java"
BT_ATTRIBUTES = ROOT / "app/src/dev/idroid/panel/BluetoothAttributes.java"

STUBS = {
    "android/Manifest.java": """
package android;
public final class Manifest {
    public static final class permission {
        public static final String BLUETOOTH_SCAN = "scan";
        public static final String BLUETOOTH_CONNECT = "connect";
    }
}
""",
    "android/app/Activity.java": """
package android.app;
import android.content.Context;
public class Activity extends Context {
    public boolean hasWindowFocus() { return true; }
    public void runOnUiThread(Runnable r) { r.run(); }
}
""",
    "android/bluetooth/BluetoothAdapter.java": """
package android.bluetooth;
import android.bluetooth.le.BluetoothLeScanner;
public class BluetoothAdapter {
    public boolean isEnabled() { return true; }
    public BluetoothLeScanner getBluetoothLeScanner() { return null; }
}
""",
    "android/bluetooth/BluetoothDevice.java": """
package android.bluetooth;
public class BluetoothDevice {
    public String getAddress() { return "00:00:00:00:00:00"; }
    public int getAddressType() { return 0; }
}
""",
    "android/bluetooth/BluetoothManager.java": """
package android.bluetooth;
public class BluetoothManager {
    public BluetoothAdapter getAdapter() { return null; }
}
""",
    "android/bluetooth/le/BluetoothLeScanner.java": """
package android.bluetooth.le;
import java.util.List;
public class BluetoothLeScanner {
    public void startScan(ScanCallback cb) {}
    public void startScan(List<Object> filters, ScanSettings settings, ScanCallback cb) {}
    public void stopScan(ScanCallback cb) {}
}
""",
    "android/bluetooth/le/ScanCallback.java": """
package android.bluetooth.le;
public abstract class ScanCallback {
    public void onScanResult(int callbackType, ScanResult result) {}
    public void onScanFailed(int errorCode) {}
}
""",
    "android/bluetooth/le/ScanRecord.java": """
package android.bluetooth.le;
import android.os.ParcelUuid;
import java.util.Collections;
import java.util.List;
public class ScanRecord {
    public byte[] getBytes() { return new byte[0]; }
    public List<ParcelUuid> getServiceUuids() { return Collections.emptyList(); }
}
""",
    "android/bluetooth/le/ScanResult.java": """
package android.bluetooth.le;
import android.bluetooth.BluetoothDevice;
public class ScanResult {
    public BluetoothDevice getDevice() { return new BluetoothDevice(); }
    public ScanRecord getScanRecord() { return new ScanRecord(); }
    public int getRssi() { return -50; }
    public int getAdvertisingSid() { return 0; }
    public boolean isConnectable() { return false; }
}
""",
    "android/bluetooth/le/ScanSettings.java": """
package android.bluetooth.le;
public class ScanSettings {
    public static final int SCAN_MODE_LOW_LATENCY = 2;
    public static class Builder {
        public Builder setScanMode(int m) { return this; }
        public ScanSettings build() { return new ScanSettings(); }
    }
}
""",
    "android/content/Context.java": """
package android.content;
import android.content.pm.PackageManager;
import java.io.File;
public class Context {
    public File filesDir = new File(".");
    public Context getApplicationContext() { return this; }
    public File getFilesDir() { return filesDir; }
    public PackageManager getPackageManager() { return new PackageManager(); }
    public int checkSelfPermission(String p) { return PackageManager.PERMISSION_GRANTED; }
    public <T> T getSystemService(Class<T> cls) { return null; }
}
""",
    "android/content/pm/PackageManager.java": """
package android.content.pm;
public class PackageManager {
    public static final int PERMISSION_GRANTED = 0;
    public static final String FEATURE_BLUETOOTH = "bt";
    public static final String FEATURE_BLUETOOTH_LE = "ble";
    public boolean hasSystemFeature(String f) { return true; }
}
""",
    "android/net/Credentials.java": """
package android.net;
public class Credentials {
    public int getUid() { return android.os.Process.myUid(); }
}
""",
    "android/net/LocalServerSocket.java": """
package android.net;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
public class LocalServerSocket {
    public static boolean throwOnCreate;
    public static int created;
    public static int closed;
    public static volatile BlockingQueue<LocalSocket> incoming;
    private static final LocalSocket SENTINEL = new LocalSocket(-1);
    private volatile boolean isClosed;
    public LocalServerSocket(FileDescriptor fd) throws IOException {
        if (throwOnCreate) throw new IOException("server socket failed");
        created++;
    }
    public LocalSocket accept() throws IOException {
        BlockingQueue<LocalSocket> q = incoming;
        if (q == null || isClosed) throw new IOException("closed");
        try {
            LocalSocket next = q.take();
            if (isClosed || next == SENTINEL) throw new IOException("closed");
            return next;
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }
    public void close() throws IOException {
        isClosed = true;
        closed++;
        BlockingQueue<LocalSocket> q = incoming;
        if (q != null) q.offer(SENTINEL);
    }
    public static void wake() {
        BlockingQueue<LocalSocket> q = incoming;
        if (q != null) q.offer(SENTINEL);
    }
}
""",
    "android/net/LocalSocket.java": """
package android.net;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
public class LocalSocket implements Closeable {
    public static final int SOCKET_SEQPACKET = 3;
    public static boolean throwOnBind;
    public static int created;
    public static int closed;
    private final FileDescriptor fd = new FileDescriptor();
    public final CountDownLatch closedLatch = new CountDownLatch(1);
    public byte[] payload;
    public LocalSocket(int type) { if (type >= 0) created++; }
    public LocalSocket(byte[] payload) { this.payload = payload; }
    public void bind(LocalSocketAddress addr) throws IOException {
        if (throwOnBind) throw new IOException("bind failed");
    }
    public FileDescriptor getFileDescriptor() { return fd; }
    public Credentials getPeerCredentials() throws IOException { return new Credentials(); }
    public FileDescriptor[] getAncillaryFileDescriptors() throws IOException { return null; }
    @Override public void close() throws IOException {
        if (payload == null) closed++;
        closedLatch.countDown();
    }
}
""",
    "android/net/LocalSocketAddress.java": """
package android.net;
public class LocalSocketAddress {
    public enum Namespace { FILESYSTEM }
    public LocalSocketAddress(String name, Namespace ns) {}
}
""",
    "android/net/MacAddress.java": """
package android.net;
public class MacAddress {
    public static MacAddress fromString(String s) { return new MacAddress(); }
    public byte[] toByteArray() { return new byte[6]; }
}
""",
    "android/os/Build.java": """
package android.os;
public class Build {
    public static final class VERSION {
        public static final int SDK_INT = 35;
    }
}
""",
    "android/os/ParcelUuid.java": """
package android.os;
import java.util.UUID;
public class ParcelUuid {
    public UUID getUuid() { return new UUID(0, 0); }
}
""",
    "android/os/Process.java": """
package android.os;
public class Process {
    public static int myUid() { return 1000; }
}
""",
    "android/os/SystemClock.java": """
package android.os;
public class SystemClock {
    public static long elapsedRealtime() { return 1000L; }
}
""",
    "android/system/ErrnoException.java": """
package android.system;
public class ErrnoException extends Exception {
    public final int errno;
    public ErrnoException(String fn, int errno) { super(fn); this.errno = errno; }
}
""",
    "android/system/Os.java": """
package android.system;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
public class Os {
    public static int lstatErrno = OsConstants.ENOENT;
    public static int lstatMode = 0;
    public static int lstatUid = 1000;
    public static final Map<FileDescriptor, byte[]> pendingReads = new ConcurrentHashMap<>();
    public static StructStat lstat(String path) throws ErrnoException {
        if (lstatErrno != 0) throw new ErrnoException("lstat", lstatErrno);
        return new StructStat(lstatMode, lstatUid);
    }
    public static void shutdown(FileDescriptor fd, int how) throws ErrnoException {
        android.net.LocalServerSocket.wake();
    }
    public static int poll(StructPollfd[] fds, int timeoutMs) throws ErrnoException {
        if (fds.length > 0 && pendingReads.containsKey(fds[0].fd)) {
            fds[0].revents = (short) OsConstants.POLLIN;
            return 1;
        }
        return 0;
    }
    public static int fcntlInt(FileDescriptor fd, int cmd, int arg) throws ErrnoException { return 0; }
    public static int read(FileDescriptor fd, byte[] buf, int off, int len) throws ErrnoException, IOException {
        byte[] data = pendingReads.remove(fd);
        if (data == null) return 0;
        int n = Math.min(len, data.length);
        System.arraycopy(data, 0, buf, off, n);
        return n;
    }
    public static int write(FileDescriptor fd, byte[] buf, int off, int len) throws ErrnoException, IOException { return len; }
}
""",
    "android/system/OsConstants.java": """
package android.system;
public class OsConstants {
    public static final int ENOENT = 2;
    public static final int EACCES = 13;
    public static final int SHUT_RDWR = 2;
    public static final int POLLIN = 1;
    public static final int POLLHUP = 16;
    public static final int POLLERR = 8;
    public static final int POLLNVAL = 32;
    public static final int F_SETFL = 4;
    public static final int O_NONBLOCK = 2048;
    public static boolean S_ISSOCK(int mode) { return (mode & 0170000) == 0140000; }
}
""",
    "android/system/StructPollfd.java": """
package android.system;
import java.io.FileDescriptor;
public class StructPollfd {
    public FileDescriptor fd;
    public short events;
    public short revents;
}
""",
    "android/system/StructStat.java": """
package android.system;
public class StructStat {
    public final int st_mode;
    public final int st_uid;
    public StructStat(int mode, int uid) { this.st_mode = mode; this.st_uid = uid; }
}
""",
    "android/util/Log.java": """
package android.util;
public class Log {
    public static int w(String tag, String msg) { return 0; }
    public static int w(String tag, String msg, Throwable t) { return 0; }
    public static int i(String tag, String msg) { return 0; }
}
""",
    "dev/idroid/panel/BluetoothGattClient.java": """
package dev.idroid.panel;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.os.ParcelUuid;
import android.system.ErrnoException;
import android.system.StructPollfd;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.List;
final class BluetoothGattClient {
    BluetoothGattClient(FileDescriptor fd, List<ParcelUuid> uuids) {}
    void run(Context c, BluetoothDevice d, StructPollfd[] fds) throws ErrnoException, IOException {}
}
""",
    "dev/idroid/panel/BluetoothInquiry.java": """
package dev.idroid.panel;
import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.system.StructPollfd;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
final class BluetoothInquiry {
    static final AtomicInteger scanCalls = new AtomicInteger();
    static volatile CountDownLatch scanEntered;
    static volatile CountDownLatch releaseScan;
    static boolean idle(Context c, BluetoothAdapter a) { return true; }
    static void scan(Context c, StructPollfd[] fds, BluetoothDiscovery d, BluetoothPairing p, long t, boolean repeat) {
        scanCalls.incrementAndGet();
        CountDownLatch entered = scanEntered;
        if (entered != null) entered.countDown();
        CountDownLatch release = releaseScan;
        if (release != null) {
            try { release.await(); } catch (InterruptedException ignored) {}
        }
    }
}
""",
    "dev/idroid/panel/BluetoothPairing.java": """
package dev.idroid.panel;
import android.net.LocalSocket;
final class BluetoothPairing {
    final BluetoothDiscovery.AudioPeers<Object> audio = new BluetoothDiscovery.AudioPeers<>();
    void request(LocalSocket s) {}
    void select(LocalSocket s, byte[] req, long now) {}
    void startCarInquiry(LocalSocket s) {}
    void stopCarInquiry() {}
}
""",
    "dev/idroid/panel/HomeReady.java": """
package dev.idroid.panel;
import android.content.Context;
final class HomeReady {
    static boolean ready;
    static boolean isSince(Context c, long ms) { return ready; }
}
""",
    "dev/idroid/panel/Kernel.java": """
package dev.idroid.panel;
final class Kernel {
    static boolean carPlayBluetooth() { return false; }
}
""",
    "dev/idroid/panel/Device.java": """
package dev.idroid.panel;
import android.content.Context;
import java.io.File;
enum Device {
    PHONE, PHONE_18, PAD, MAC, WATCH;
    static Device selected = PHONE;
    static Device current(Context c) { return selected; }
    File home(Context c) { return this == PAD ? new File(c.getFilesDir(), "pad") : c.getFilesDir(); }
    boolean iphone() { return this == PHONE || this == PHONE_18; }
    boolean latest() { return this != PHONE_18; }
}
""",
}

HARNESS = """
package dev.idroid.panel;

import android.app.Activity;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.system.Os;
import android.system.OsConstants;

public class BluetoothLinkInitHarness {
    public static void main(String[] args) {
        if (!BluetoothLink.guest(Device.PHONE) || !BluetoothLink.guest(Device.PAD)
                || BluetoothLink.guest(Device.PHONE_18) || BluetoothLink.guest(Device.MAC)
                || BluetoothLink.guest(Device.WATCH))
            throw new AssertionError("wrong Bluetooth guest capabilities");
        Activity activity = new Activity();
        BluetoothPairing pairing = new BluetoothPairing();
        java.io.File phonePath = BluetoothLink.path(activity);
        Device.selected = Device.PAD;
        if (!BluetoothLink.path(activity).equals(new java.io.File(activity.filesDir, "pad/discovery.sock"))
                || phonePath.equals(BluetoothLink.path(activity)))
            throw new AssertionError("iPad socket isolation");
        Device.selected = Device.PHONE;

        // 1. lstat failure (non-ENOENT) must not allocate or leak a LocalSocket.
        LocalSocket.created = 0;
        LocalSocket.closed = 0;
        Os.lstatErrno = OsConstants.EACCES;
        BluetoothLink link = BluetoothLink.open(activity, () -> {}, () -> {}, pairing);
        if (link != null) throw new AssertionError("expected null on EACCES");
        if (LocalSocket.created != 0 || LocalSocket.closed != 0) {
            throw new AssertionError("LocalSocket allocated before lstat check: created="
                    + LocalSocket.created + " closed=" + LocalSocket.closed);
        }

        // 2. Non-socket existing file must not allocate or leak a LocalSocket.
        Os.lstatErrno = 0;
        Os.lstatMode = 0100644; // regular file, not socket
        link = BluetoothLink.open(activity, () -> {}, () -> {}, pairing);
        if (link != null) throw new AssertionError("expected null on non-socket path");
        if (LocalSocket.created != 0 || LocalSocket.closed != 0) {
            throw new AssertionError("LocalSocket allocated before socket check");
        }

        // 3. bind() failure closes the newly created LocalSocket.
        Os.lstatErrno = OsConstants.ENOENT;
        LocalSocket.throwOnBind = true;
        link = BluetoothLink.open(activity, () -> {}, () -> {}, pairing);
        if (link != null) throw new AssertionError("expected null on bind failure");
        if (LocalSocket.created != 1 || LocalSocket.closed != 1) {
            throw new AssertionError("LocalSocket not closed on bind failure: created="
                    + LocalSocket.created + " closed=" + LocalSocket.closed);
        }

        // 4. LocalServerSocket constructor failure closes the LocalSocket.
        LocalSocket.throwOnBind = false;
        LocalServerSocket.throwOnCreate = true;
        link = BluetoothLink.open(activity, () -> {}, () -> {}, pairing);
        if (link != null) throw new AssertionError("expected null on LocalServerSocket failure");
        if (LocalSocket.created != 2 || LocalSocket.closed != 2) {
            throw new AssertionError("LocalSocket not closed on server socket failure: created="
                    + LocalSocket.created + " closed=" + LocalSocket.closed);
        }

        // 5. A busy Classic worker consumes the skipped iPhone inquiry's tap so a
        //    subsequent inquiry without fresh input cannot reuse that tap.
        LocalServerSocket.throwOnCreate = false;
        LocalServerSocket.incoming = new java.util.concurrent.LinkedBlockingQueue<>();
        HomeReady.ready = true;
        BluetoothInquiry.scanCalls.set(0);
        BluetoothInquiry.scanEntered = new java.util.concurrent.CountDownLatch(1);
        BluetoothInquiry.releaseScan = new java.util.concurrent.CountDownLatch(1);
        link = BluetoothLink.open(activity, () -> {}, () -> {}, pairing);
        if (link == null) throw new AssertionError("expected live BluetoothLink");
        try {
            link.input();
            LocalSocket first = new LocalSocket(new byte[]{'I'});
            Os.pendingReads.put(first.getFileDescriptor(), first.payload);
            LocalServerSocket.incoming.offer(first);
            if (!BluetoothInquiry.scanEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))
                throw new AssertionError("first Classic inquiry did not start");

            // Second tap arrives while the first Classic worker is still running.
            link.input();
            LocalSocket skipped = new LocalSocket(new byte[]{'I'});
            Os.pendingReads.put(skipped.getFileDescriptor(), skipped.payload);
            LocalServerSocket.incoming.offer(skipped);
            if (!skipped.closedLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
                throw new AssertionError("busy Classic inquiry should be rejected");

            // Let the first Classic worker finish so classic becomes null again.
            BluetoothInquiry.releaseScan.countDown();
            if (!first.closedLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
                throw new AssertionError("first Classic inquiry did not close");
            // Allow scan()'s finally block to clear classic after try-with-resources close().
            Thread.sleep(50);

            // A third inquiry without fresh input must not reuse the skipped tap.
            LocalSocket reused = new LocalSocket(new byte[]{'I'});
            Os.pendingReads.put(reused.getFileDescriptor(), reused.payload);
            LocalServerSocket.incoming.offer(reused);
            if (!reused.closedLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
                throw new AssertionError("follow-up inquiry without fresh input should be rejected");
            if (BluetoothInquiry.scanCalls.get() != 1)
                throw new AssertionError("skipped tap was reused: scanCalls=" + BluetoothInquiry.scanCalls.get());

            // A fourth inquiry with fresh input must succeed, proving classic was idle.
            BluetoothInquiry.scanEntered = new java.util.concurrent.CountDownLatch(1);
            BluetoothInquiry.releaseScan = new java.util.concurrent.CountDownLatch(0);
            link.input();
            LocalSocket fresh = new LocalSocket(new byte[]{'I'});
            Os.pendingReads.put(fresh.getFileDescriptor(), fresh.payload);
            LocalServerSocket.incoming.offer(fresh);
            if (!BluetoothInquiry.scanEntered.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    || !fresh.closedLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
                throw new AssertionError("fresh inquiry after idle worker did not run");
            if (BluetoothInquiry.scanCalls.get() != 2)
                throw new AssertionError("expected second scan with fresh input: scanCalls="
                        + BluetoothInquiry.scanCalls.get());
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        } finally {
            BluetoothInquiry.releaseScan.countDown();
            link.close();
            LocalServerSocket.incoming = null;
        }
    }
}
"""


class BluetoothLinkInitTest(unittest.TestCase):
    def test_bluetooth_link_constructor_cleanup(self):
        javac = shutil.which("javac")
        java = shutil.which("java")
        self.assertIsNotNone(javac, "javac not found")
        self.assertIsNotNone(java, "java not found")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "src"
            classes = Path(tmp) / "classes"
            classes.mkdir()
            for rel, content in STUBS.items():
                path = src / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(content, encoding="utf-8")
            harness = src / "dev/idroid/panel/BluetoothLinkInitHarness.java"
            harness.parent.mkdir(parents=True, exist_ok=True)
            harness.write_text(HARNESS, encoding="utf-8")
            sources = [str(p) for p in src.rglob("*.java")] + [str(BT_DISCOVERY), str(BT_ATTRIBUTES), str(BT_LINK)]
            compile_res = subprocess.run(
                [javac, "--release", "8", "-encoding", "UTF-8", "-Xlint:-options", "-nowarn",
                 "-d", str(classes), *sources],
                capture_output=True, text=True,
            )
            self.assertEqual(compile_res.returncode, 0, compile_res.stderr)
            run_res = subprocess.run(
                [java, "-cp", str(classes), "dev.idroid.panel.BluetoothLinkInitHarness"],
                capture_output=True, text=True,
            )
            self.assertEqual(run_res.returncode, 0, run_res.stderr + run_res.stdout)


if __name__ == "__main__":
    unittest.main()
