// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Host JVM tests for VolumeLink wire protocol, close-on-stop wakeup, and connect/stop races. */
public final class VolumeLinkTest {
    private static final int MAGIC = 0x4C564449;
    private static final int REPLAY = 0x52564449;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError("FAIL: " + label);
        System.out.println("ok: " + label);
    }

    private static byte[] record(int magic, float volume) {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(magic).putFloat(volume).array();
    }

    /** In-memory blocking channel whose close() wakes a blocked reader, matching HostSocket.close(). */
    private static final class FakeChannel implements VolumeLink.Channel {
        private final Object lock = new Object();
        private final ArrayDeque<Byte> rx = new ArrayDeque<>();
        private final ByteArrayOutputStream tx = new ByteArrayOutputStream();
        private final CountDownLatch txReady;
        private final CountDownLatch readBlocked = new CountDownLatch(1);
        final CountDownLatch closedLatch = new CountDownLatch(1);
        boolean closed;

        FakeChannel(int expectTxBytes) {
            this.txReady = new CountDownLatch(expectTxBytes > 0 ? 1 : 0);
            this.expectTxBytes = expectTxBytes;
        }

        private final int expectTxBytes;

        void feed(byte[] data) {
            synchronized (lock) {
                for (byte b : data) rx.addLast(b);
                lock.notifyAll();
            }
        }

        byte[] written() {
            synchronized (lock) {
                return tx.toByteArray();
            }
        }

        boolean awaitReadBlocked() throws InterruptedException {
            return readBlocked.await(2, TimeUnit.SECONDS);
        }

        boolean awaitTx() throws InterruptedException {
            return txReady.await(2, TimeUnit.SECONDS);
        }

        @Override
        public InputStream getInputStream() {
            return new InputStream() {
                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    int n = read(one, 0, 1);
                    return n < 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    synchronized (lock) {
                        while (rx.isEmpty() && !closed) {
                            readBlocked.countDown();
                            try {
                                lock.wait();
                            } catch (InterruptedException e) {
                                throw new IOException("interrupted", e);
                            }
                        }
                        if (rx.isEmpty()) throw new IOException("closed");
                        int n = 0;
                        while (n < len && !rx.isEmpty()) {
                            b[off + n++] = rx.removeFirst();
                        }
                        return n;
                    }
                }
            };
        }

        @Override
        public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    synchronized (lock) {
                        if (closed) throw new IOException("closed");
                        tx.write(b, off, len);
                        if (expectTxBytes > 0 && tx.size() >= expectTxBytes) txReady.countDown();
                    }
                }
            };
        }

        @Override
        public void close() {
            synchronized (lock) {
                closed = true;
                lock.notifyAll();
            }
            closedLatch.countDown();
        }
    }

    private static void testProtocolAndStopWhileBlocked() throws Exception {
        FakeChannel ch = new FakeChannel(8);
        ch.feed(record(REPLAY, 0.25f));
        ch.feed(record(MAGIC, 0.75f));

        List<String> events = new ArrayList<>();
        CountDownLatch twoEvents = new CountDownLatch(2);
        CountDownLatch connected = new CountDownLatch(1);
        AtomicInteger connects = new AtomicInteger();

        VolumeLink link = new VolumeLink("/fake/volume.sock", (vol, replay) -> {
            synchronized (events) {
                events.add(replay + ":" + vol);
            }
            twoEvents.countDown();
        }, () -> {
            connected.countDown();
        }, path -> {
            connects.incrementAndGet();
            return ch;
        });

        // Pre-connect stale update must be cleared on connect before onConnected runs.
        link.set(0.10f);
        link.start();
        check(connected.await(2, TimeUnit.SECONDS), "onConnected fired");
        check(twoEvents.await(2, TimeUnit.SECONDS), "received REPLAY and MAGIC records");
        check(events.size() == 2 && "true:0.25".equals(events.get(0)) && "false:0.75".equals(events.get(1)),
                "dispatched REPLAY and live volume records in order");

        // Live set() encodes little-endian IDVL + float.
        link.set(0.50f);
        check(ch.awaitTx(), "writer sent live volume record");
        byte[] tx = ch.written();
        ByteBuffer wb = ByteBuffer.wrap(tx).order(ByteOrder.LITTLE_ENDIAN);
        check(tx.length == 8 && wb.getInt() == MAGIC && wb.getFloat() == 0.50f,
                "stale pre-connect step dropped and live step encoded as IDVL+0.5f");

        // stop() closes the active channel to wake the blocked reader promptly.
        check(ch.awaitReadBlocked(), "reader blocked waiting for next record");
        link.stop();
        check(ch.closedLatch.await(2, TimeUnit.SECONDS), "stop() closed active channel");
        check(connects.get() == 1, "stopped link did not reconnect");
    }

    private static void testStopDuringConnectRace() throws Exception {
        CountDownLatch inConnect = new CountDownLatch(1);
        CountDownLatch releaseConnect = new CountDownLatch(1);
        FakeChannel late = new FakeChannel(0);
        AtomicBoolean onConnectedCalled = new AtomicBoolean();
        AtomicInteger connects = new AtomicInteger();

        VolumeLink link = new VolumeLink("/fake/volume.sock", (vol, replay) -> {
            throw new AssertionError("listener must not run after stop()");
        }, () -> onConnectedCalled.set(true), path -> {
            connects.incrementAndGet();
            inConnect.countDown();
            try {
                releaseConnect.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return late;
        });

        link.start();
        check(inConnect.await(2, TimeUnit.SECONDS), "connector entered");
        link.stop();
        releaseConnect.countDown();
        check(late.closedLatch.await(2, TimeUnit.SECONDS),
                "late channel returned after stop() is closed immediately");
        check(!onConnectedCalled.get() && connects.get() == 1,
                "stop() during connect skips onConnected and does not retry");
    }

    private static void testStopBeforeStart() {
        AtomicInteger connects = new AtomicInteger();
        VolumeLink link = new VolumeLink("/fake/volume.sock", (vol, replay) -> { }, null, path -> {
            connects.incrementAndGet();
            return new FakeChannel(0);
        });
        link.stop();
        link.start();
        check(connects.get() == 0, "start() after stop() is a no-op");
    }

    public static void main(String[] args) throws Exception {
        testProtocolAndStopWhileBlocked();
        testStopDuringConnectRace();
        testStopBeforeStart();
        System.out.println("VolumeLinkTest passed");
    }
}
