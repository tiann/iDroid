// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Log;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Clean-room Android 17 (API 37+) Classic BR/EDR L2CAP PSM 0x1001 passthrough bridge
 * connecting macOS bluetoothd's native AACP client directly to paired AirPods/Beats.
 */
final class BluetoothAapChannel implements BluetoothSink.AapBridge {
    private static final String TAG = "iDroidBluetooth";
    static final int PSM_AAP = 0x1001;
    static final UUID AAP_UUID = UUID.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a");
    static final UUID AAP_UUID_REVERSED = UUID.fromString("2a72e02b-7b99-778f-014d-ad0b7221ec74");
    private static final AtomicBoolean hiddenApiExempted = new AtomicBoolean();

    private final BluetoothDevice device;
    private final Object writeLock = new Object();
    private volatile BluetoothSocket socket;
    private volatile OutputStream out;
    private volatile boolean closed;
    private volatile int generation;
    private int txLogged, rxLogged;

    BluetoothAapChannel(BluetoothDevice device) {
        this.device = device;
    }

    static boolean supportsAap(BluetoothDevice device) {
        if (device == null || Build.VERSION.SDK_INT < 37) return false;
        try {
            return hasAapUuid(device.getUuids());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean hasAapUuid(ParcelUuid[] uuids) {
        if (uuids == null) return false;
        for (ParcelUuid pu : uuids) {
            if (pu == null) continue;
            UUID u = pu.getUuid();
            if (AAP_UUID.equals(u) || AAP_UUID_REVERSED.equals(u)) return true;
        }
        return false;
    }

    /**
     * Initial Apple PnP Product ID hint for SDP Device ID (0x1200) so macOS bluetoothd
     * recognizes an Apple audio accessory and opens AACP on L2CAP PSM 0x1001. Requires an
     * advertised Apple AAP UUID; the device name is only used as a model hint afterward.
     */
    static int inferAppleProductId(BluetoothDevice device) {
        if (!supportsAap(device)) return 0;
        try {
            return inferAppleProductId(device.getUuids(), device.getName());
        } catch (RuntimeException ignored) {
            return 0x2014;
        }
    }

    static int inferAppleProductId(ParcelUuid[] uuids, String name) {
        if (!hasAapUuid(uuids)) return 0;
        if (name != null) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.contains("max")) return 0x200A;
            if (lower.contains("pro")) return 0x2014;
            if (lower.contains("beats")) return 0x2012;
            if (lower.contains("airpods")) return 0x2013;
        }
        return 0x2014;
    }

    @Override public void open(BluetoothSink.AapListener listener) {
        if (Build.VERSION.SDK_INT < 37) {
            listener.onAapConnectResult(false);
            return;
        }
        int gen;
        synchronized (writeLock) {
            closeSocketLocked();
            closed = false;
            gen = ++generation;
        }
        Thread t = new Thread(() -> connectAndPump(gen, listener), "bt-aap-rx-" + gen);
        t.setDaemon(true);
        t.start();
    }

    private static void ensureHiddenApiExempted() {
        if (Build.VERSION.SDK_INT >= 28 && hiddenApiExempted.compareAndSet(false, true)) {
            try {
                boolean ok = HiddenApiBypass.addHiddenApiExemptions(
                        "Landroid/bluetooth/BluetoothSocket;",
                        "Landroid/bluetooth/BluetoothDevice;");
                Log.i(TAG, "AAP HiddenApiBypass exemptions added=" + ok);
            } catch (Throwable t) {
                Log.w(TAG, "AAP HiddenApiBypass exemptions failed: " + t);
            }
        }
    }

    private BluetoothSocket createClassicL2capSocket(boolean secure) throws IOException {
        if (Build.VERSION.SDK_INT < 37) {
            throw new IOException("API 37 required for Classic L2CAP PSM 0x1001");
        }
        ensureHiddenApiExempted();
        Constructor<?> ctor6 = null, ctor7 = null, ctor8 = null, ctor9 = null;
        try {
            for (Executable ex : HiddenApiBypass.getDeclaredMethods(BluetoothSocket.class)) {
                if (!(ex instanceof Constructor<?>)) continue;
                Constructor<?> c = (Constructor<?>) ex;
                Class<?>[] p = c.getParameterTypes();
                if (p.length == 6
                        && p[0] == int.class && p[1] == boolean.class && p[2] == boolean.class
                        && p[3] == BluetoothDevice.class && p[4] == int.class && p[5] == ParcelUuid.class) {
                    ctor6 = c;
                } else if (p.length == 7
                        && p[0] == int.class && p[1] == int.class
                        && p[2] == boolean.class && p[3] == boolean.class
                        && p[4] == BluetoothDevice.class && p[5] == int.class && p[6] == ParcelUuid.class) {
                    ctor7 = c;
                } else if (p.length == 8
                        && p[0] == int.class && p[1] == boolean.class && p[2] == boolean.class
                        && p[3] == BluetoothDevice.class && p[4] == int.class && p[5] == ParcelUuid.class
                        && p[6] == boolean.class && p[7] == boolean.class) {
                    ctor8 = c;
                } else if (p.length == 9
                        && p[0] == int.class && p[1] == int.class
                        && p[2] == boolean.class && p[3] == boolean.class
                        && p[4] == BluetoothDevice.class && p[5] == int.class && p[6] == ParcelUuid.class
                        && p[7] == boolean.class && p[8] == boolean.class) {
                    ctor9 = c;
                }
            }
            if (ctor6 != null) {
                ctor6.setAccessible(true);
                return (BluetoothSocket) ctor6.newInstance(
                        BluetoothSocket.TYPE_L2CAP, secure, secure, device, PSM_AAP, null);
            }
            if (ctor7 != null) {
                ctor7.setAccessible(true);
                return (BluetoothSocket) ctor7.newInstance(
                        BluetoothSocket.TYPE_L2CAP, -1, secure, secure, device, PSM_AAP, null);
            }
            if (ctor8 != null) {
                ctor8.setAccessible(true);
                return (BluetoothSocket) ctor8.newInstance(
                        BluetoothSocket.TYPE_L2CAP, secure, secure, device, PSM_AAP, null, false, false);
            }
            if (ctor9 != null) {
                ctor9.setAccessible(true);
                return (BluetoothSocket) ctor9.newInstance(
                        BluetoothSocket.TYPE_L2CAP, -1, secure, secure, device, PSM_AAP, null, false, false);
            }
            String method = secure ? "createL2capSocket" : "createInsecureL2capSocket";
            return (BluetoothSocket) HiddenApiBypass.invoke(BluetoothDevice.class, device, method, PSM_AAP);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IOException("reflect L2CAP ctor failed: " + cause.getClass().getSimpleName()
                    + ": " + cause.getMessage(), cause);
        } catch (Throwable t) {
            throw new IOException("reflect L2CAP ctor failed: " + t.getClass().getSimpleName()
                    + ": " + t.getMessage(), t);
        }
    }

    private BluetoothSocket connectL2cap() throws IOException {
        if (Build.VERSION.SDK_INT < 37) {
            throw new IOException("API 37 required for Classic L2CAP PSM 0x1001");
        }
        IOException firstError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            boolean secure = attempt == 0;
            BluetoothSocket candidate = null;
            try {
                candidate = createClassicL2capSocket(secure);
                Log.i(TAG, "AAP L2CAP PSM 0x1001 connecting via BluetoothSocket(TYPE_L2CAP, 0x1001, secure="
                        + secure + ")");
                candidate.connect();
                Log.i(TAG, "AAP L2CAP PSM 0x1001 connected (secure=" + secure + ")");
                return candidate;
            } catch (IOException | RuntimeException e) {
                if (candidate != null) {
                    try { candidate.close(); } catch (IOException ignored) { }
                }
                if (firstError == null) {
                    firstError = e instanceof IOException ? (IOException) e : new IOException(e);
                }
                Throwable cause = e.getCause();
                String detail = e.getClass().getSimpleName() + ": " + e.getMessage()
                        + (cause != null ? " [cause=" + cause.getClass().getSimpleName() + ": " + cause.getMessage() + "]" : "");
                Log.w(TAG, "AAP L2CAP PSM 0x1001 attempt failed (secure=" + secure + "): " + detail);
            }
        }
        throw firstError != null ? firstError : new IOException("AAP L2CAP connect failed");
    }

    private void connectAndPump(int gen, BluetoothSink.AapListener listener) {
        BluetoothSocket sock = null;
        boolean notifiedConnected = false;
        try {
            sock = connectL2cap();
            synchronized (writeLock) {
                if (closed || generation != gen) {
                    try { sock.close(); } catch (IOException ignored) { }
                    listener.onAapConnectResult(false);
                    return;
                }
                socket = sock;
                out = sock.getOutputStream();
            }
            InputStream in = sock.getInputStream();
            notifiedConnected = true;
            listener.onAapConnectResult(true);

            byte[] buf = new byte[BluetoothSink.MTU];
            while (!closed && generation == gen) {
                int n = in.read(buf);
                if (n <= 0) break;
                if (rxLogged < 12) {
                    rxLogged++;
                    Log.i(TAG, "AAP RX #" + rxLogged + " len=" + n + " hdr=" + headerHex(buf, n));
                }
                listener.onAapPacket(Arrays.copyOf(buf, n));
            }
        } catch (IOException | RuntimeException e) {
            if (!closed && generation == gen) {
                Log.w(TAG, "AAP L2CAP stream ended: " + e.getMessage());
            }
            if (!notifiedConnected) {
                listener.onAapConnectResult(false);
                return;
            }
        } finally {
            synchronized (writeLock) {
                if (generation == gen) {
                    closeSocketLocked();
                } else if (sock != null && sock != socket) {
                    try { sock.close(); } catch (IOException ignored) { }
                }
            }
            if (notifiedConnected && !closed && generation == gen) {
                listener.onAapClosed();
            }
        }
    }

    private void closeSocketLocked() {
        out = null;
        BluetoothSocket current = socket;
        socket = null;
        if (current != null) {
            try { current.close(); } catch (IOException ignored) { }
        }
    }

    private static String headerHex(byte[] b, int len) {
        int show = Math.min(len, 8);
        StringBuilder sb = new StringBuilder(show * 3);
        for (int i = 0; i < show; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format(Locale.ROOT, "%02x", b[i] & 255));
        }
        return sb.toString();
    }

    @Override public void send(byte[] payload) throws IOException {
        if (closed) throw new IOException("AAP channel closed");
        synchronized (writeLock) {
            OutputStream stream = out;
            if (stream == null || closed) throw new IOException("AAP stream not connected");
            if (txLogged < 12) {
                txLogged++;
                Log.i(TAG, "AAP TX #" + txLogged + " len=" + payload.length + " hdr=" + headerHex(payload, payload.length));
            }
            stream.write(payload);
            stream.flush();
        }
    }

    @Override public void close() {
        synchronized (writeLock) {
            closed = true;
            generation++;
            closeSocketLocked();
        }
    }
}
