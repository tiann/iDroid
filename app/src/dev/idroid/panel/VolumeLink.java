// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * The speaker's volume, from the driver in the guest: 8-byte records, u32 'IDVL' and f32,
 * 0..1, one when iOS's volume changes (ikernel's volume link, a socket in this app's files
 * directory). The app sets the phone's media volume to it, so the sound heard is the volume
 * iOS shows — the keys go to iOS, so its HUD is the one that appears.
 */
final class VolumeLink {
    private static final int MAGIC = 0x4C564449;  // 'IDVL'
    private static final int REPLAY = 0x52564449;  // 'IDVR': the level from before the link went

    interface Listener {
        /** iOS's volume, 0..1, and whether it is a replay of the level from before the link
         *  went (which is not an update: it may be older than the phone's own). */
        void onVolume(float volume, boolean replay);
    }

    interface Channel extends Closeable {
        InputStream getInputStream();
        OutputStream getOutputStream() throws IOException;
    }

    interface Connector {
        Channel connect(String socketPath) throws IOException;
    }

    private static Channel connectHostSocket(String socketPath) throws IOException {
        HostSocket hs = HostSocket.connect(new File(socketPath));
        return new Channel() {
            @Override public InputStream getInputStream() { return hs.getInputStream(); }
            @Override public OutputStream getOutputStream() throws IOException { return hs.getOutputStream(); }
            @Override public void close() throws IOException { hs.close(); }
        };
    }

    private final String path;  // ikernel's socket, in this app's files directory
    private final Listener listener;
    private final Runnable onConnected;  // optional: the answer said before a record is read
    private final Connector connector;
    private final Object lock = new Object();
    private final LinkedBlockingQueue<Float> outgoing = new LinkedBlockingQueue<>();
    private volatile boolean running = true;
    private volatile Channel socket;
    private Thread writer;
    private Thread thread;

    VolumeLink(String socketPath, Listener listener) {
        this(socketPath, listener, null, VolumeLink::connectHostSocket);
    }

    VolumeLink(String socketPath, Listener listener, Runnable onConnected) {
        this(socketPath, listener, onConnected, VolumeLink::connectHostSocket);
    }

    VolumeLink(String socketPath, Listener listener, Runnable onConnected, Connector connector) {
        this.path = socketPath;
        this.listener = listener;
        this.onConnected = onConnected;
        this.connector = connector;
    }

    /** The phone's media volume, 0..1: iOS's own follows it. */
    void set(float volume) {
        outgoing.offer(volume);
    }

    void start() {
        synchronized (lock) {
            if (!running || thread != null) return;
            thread = new Thread(this::run, "volume-link");
            thread.start();
        }
    }

    void stop() {
        Channel s;
        Thread w;
        Thread t;
        synchronized (lock) {
            running = false;
            s = socket;
            w = writer;
            t = thread;
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (w != null) w.interrupt();
        if (t != null) t.interrupt();
    }

    private void run() {
        byte[] record = new byte[8];
        int attempt = 0;
        while (running) {
            Channel s = null;
            Thread w = null;
            try {
                s = connector.connect(path);
                synchronized (lock) {
                    if (!running) break;
                    attempt = 0;
                    socket = s;
                }
                outgoing.clear();  // a step of a link that went is not this link's
                if (onConnected != null) onConnected.run();
                Channel active = s;
                Thread outThread = new Thread(() -> write(active), "volume-link-out");
                synchronized (lock) {
                    if (!running) break;
                    writer = outThread;
                    w = outThread;
                }
                w.start();
                DataInputStream in = new DataInputStream(s.getInputStream());
                while (running) {
                    in.readFully(record);
                    ByteBuffer b = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN);
                    int magic = b.getInt();
                    float volume = b.getFloat();
                    if (magic == MAGIC) listener.onVolume(volume, false);
                    else if (magic == REPLAY) listener.onVolume(volume, true);
                }
            } catch (IOException e) {
                // Not up yet, or gone: try again.
            } finally {
                synchronized (lock) {
                    if (socket == s) socket = null;
                    if (w != null && writer == w) writer = null;
                }
                if (w != null) w.interrupt();
                if (s != null) {
                    try { s.close(); } catch (IOException ignored) { }
                }
            }
            if (!running) return;
            try {
                Thread.sleep(BootWait.retryDelayMs(attempt++, 500));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void write(Channel s) {
        try {
            OutputStream out = s.getOutputStream();
            while (running && socket == s) {
                Float v = outgoing.take();
                if (!running || socket != s) break;
                ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                b.putInt(MAGIC).putFloat(v);
                out.write(b.array());
                out.flush();
            }
        } catch (IOException | InterruptedException e) {
            // The reader notices and reconnects, or the link stopped.
        }
    }
}
