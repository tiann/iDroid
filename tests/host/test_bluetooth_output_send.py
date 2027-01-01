# SPDX-License-Identifier: GPL-3.0-or-later
"""A guest that stops reading must not pin the thread that feeds it."""

from pathlib import Path
import subprocess
import tempfile
import unittest

from test_bluetooth_output import PANEL, STUBS, write_stub

# The peer's send buffer is full: no poll ever reports the socket writable, and the
# blocking write this file used waits there for as long as the guest does not read.
STUBS = dict(STUBS)
STUBS["android.os.SystemClock"] = """
    public static long elapsedRealtime() { return 0; }
    public static long uptimeMillis() { return System.nanoTime() / 1_000_000L; }
"""
STUBS["android.system.OsConstants"] = """
    public static final int POLLIN = 1;
    public static final int POLLOUT = 4;
    public static final int POLLERR = 8;
    public static final int POLLHUP = 16;
"""
STUBS["android.system.Os"] = """
    // 0: the socket never becomes writable; otherwise the revents poll reports.
    public static volatile int nextRevents = 0;
    public static int poll(StructPollfd[] fds, int timeoutMs) throws ErrnoException {
        if (nextRevents == 0) return 0;
        fds[0].revents = (short) nextRevents;
        return 1;
    }
    public static int read(java.io.FileDescriptor fd, byte[] b, int off, int len) throws ErrnoException { return 0; }
    public static int write(java.io.FileDescriptor fd, byte[] b, int off, int len) throws ErrnoException {
        try {
            Thread.sleep(60_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return len;
    }
"""

DRIVER = """
package dev.idroid.panel;

import android.content.Context;
import android.net.LocalSocket;
import java.util.concurrent.atomic.AtomicReference;

public class BluetoothOutputSendTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError("FAIL: " + message);
    }

    /** Runs send() on a thread and reports whether it came back within `waitMs`. */
    private static boolean returns(BluetoothOutput out, long waitMs, AtomicReference<Throwable> error)
            throws InterruptedException {
        Thread writer = new Thread(() -> {
            try {
                out.send(new byte[64]);
            } catch (Throwable t) {
                error.set(t);
            }
        }, "guest-write");
        writer.setDaemon(true);
        writer.start();
        writer.join(waitMs);
        return !writer.isAlive();
    }

    public static void main(String[] args) throws Exception {
        BluetoothOutput out = new BluetoothOutput(new Context(),
                new android.bluetooth.BluetoothDevice("AA:BB:CC:DD:EE:FF"), new LocalSocket(), null);

        // A full buffer, and the guest never reads: the wait has to end at the deadline.
        AtomicReference<Throwable> full = new AtomicReference<>();
        check(returns(out, 3000, full), "send() never returned with a peer that does not read");
        check(full.get() != null, "send() returned as if the PDU was written");

        // A link that is closing reports POLLOUT with POLLHUP: no wait, and no write.
        android.system.Os.nextRevents = android.system.OsConstants.POLLOUT
                | android.system.OsConstants.POLLHUP;
        AtomicReference<Throwable> hungUp = new AtomicReference<>();
        check(returns(out, 500, hungUp), "send() waited on a link that hung up");
        check(hungUp.get() != null, "send() returned as if the PDU was written to a dead link");

        System.out.println("BluetoothOutputSendTest: ok");
    }
}
"""


class BluetoothOutputSendTest(unittest.TestCase):
    def test_send_gives_up_on_a_peer_that_stops_reading(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            src = root / "src"
            out = root / "out"
            out.mkdir()
            for fqcn, body in STUBS.items():
                write_stub(src, fqcn, body)
            driver = src / "dev/idroid/panel/BluetoothOutputSendTest.java"
            driver.parent.mkdir(parents=True, exist_ok=True)
            driver.write_text(DRIVER, encoding="utf-8")
            java_files = [str(p) for p in src.rglob("*.java")]
            java_files.append(str(PANEL / "BluetoothOutput.java"))
            comp = subprocess.run(
                ["javac", "--release", "8", "-Xlint:all", "-Xlint:-options", "-encoding", "UTF-8",
                 "-d", str(out), *java_files],
                capture_output=True,
                text=True,
            )
            self.assertEqual(comp.returncode, 0, comp.stdout + comp.stderr)
            run = subprocess.run(
                ["java", "-cp", str(out), "dev.idroid.panel.BluetoothOutputSendTest"],
                capture_output=True,
                text=True,
                timeout=30,
            )
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)


if __name__ == "__main__":
    unittest.main()
