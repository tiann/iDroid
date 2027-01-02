# SPDX-License-Identifier: GPL-3.0-or-later
"""Verify NetworkCheck retries EINTR while reading guest network reports."""

from pathlib import Path
import subprocess
import tempfile
import unittest

from test_video_decoder_link import write_stub

STUBS = {
    "android.app.Activity": "public boolean isDestroyed() { return false; } public boolean isFinishing() { return false; }",
    "android.content.Context": """
        public Context getApplicationContext() { return this; }
        public String getString(int id) { return ""; }
        public String getString(int id, Object... args) { return ""; }
        public <T> T getSystemService(Class<T> cls) { return null; }
    """,
    "android.net.ConnectivityManager": """
        public Network getActiveNetwork() { return null; }
        public NetworkCapabilities getNetworkCapabilities(Network n) { return null; }
        public LinkProperties getLinkProperties(Network n) { return null; }
    """,
    "android.net.LinkProperties": "",
    "android.net.Network": "",
    "android.net.NetworkCapabilities": """
        public static final int TRANSPORT_VPN = 4;
        public static final int NET_CAPABILITY_VALIDATED = 16;
        public boolean hasTransport(int t) { return false; }
        public boolean hasCapability(int c) { return false; }
    """,
    "android.os.Build": "public static final class VERSION { public static final int SDK_INT = 35; }",
    "android.os.Handler": """
        public Handler(Looper l) {}
        public boolean post(Runnable r) { return true; }
    """,
    "android.os.Looper": "public static Looper getMainLooper() { return null; }",
    "android.os.SystemClock": """
        public static long elapsedRealtime() { return 0; }
        public static void sleep(long ms) {}
    """,
    "android.system.ErrnoException": """
        public final int errno;
        public ErrnoException(String fn, int errno) { super(fn + ":" + errno); this.errno = errno; }
    """,
    "android.system.Os": """
        public static java.io.FileDescriptor open(String p, int f, int m) throws ErrnoException { return null; }
        public static int read(java.io.FileDescriptor fd, byte[] b, int o, int l) throws ErrnoException, java.io.InterruptedIOException { return 0; }
        public static void close(java.io.FileDescriptor fd) throws ErrnoException {}
    """,
    "android.system.OsConstants": """
        public static final int EINTR = 4;
        public static final int EIO = 5;
        public static final int O_CREAT = 0;
        public static final int O_EXCL = 0;
        public static final int O_NOFOLLOW = 0;
        public static final int O_RDONLY = 0;
        public static final int O_CLOEXEC = 0;
    """,
    "android.widget.TextView": "public void setTextIsSelectable(boolean s) {}",
    "android.R": "public static final class id { public static final int message = 1; } public static final class string { public static final int cancel = 1; public static final int ok = 2; }",
    "dev.idroid.panel.R": """
        public static final class string {
            public static final int net_unknown = 1, net_offline = 2, net_enabled = 3, net_disabled = 4,
                    net_validated = 5, net_unverified = 6, net_context = 7, net_host = 8,
                    net_check = 9, net_previous = 10, net_not_running = 11, net_consent = 12,
                    net_run = 13, net_in_progress = 14, net_unavailable = 15, net_busy = 16,
                    net_report = 17, net_ok = 18, net_failed = 19, net_http = 20,
                    net_tls = 21, net_timeout = 22, net_skipped = 23;
        }
    """,
    "dev.idroid.panel.Device": """
        public final String system = "iOS";
        public static Device current(android.content.Context c) { return new Device(); }
        public boolean ios() { return true; }
        public boolean installed(android.content.Context c) { return true; }
        public java.io.File home(android.content.Context c) { return new java.io.File("."); }
    """,
    "dev.idroid.panel.Dialogs": """
        public static class Modal {
            public void setOwnerActivity(android.app.Activity a) {}
            public boolean isShowing() { return false; }
            public android.app.Activity getOwnerActivity() { return null; }
            public void setMessage(CharSequence m) {}
            public android.widget.TextView findViewById(int id) { return null; }
        }
        public interface Click { void onClick(Object d, int w); }
        public static class Builder {
            public Builder setTitle(int r) { return this; }
            public Builder setNegativeButton(int r, Click l) { return this; }
            public Builder setPositiveButton(int r, Click l) { return this; }
            public Builder setMessage(CharSequence m) { return this; }
            public Modal show() { return new Modal(); }
        }
        public static Builder builder(android.app.Activity a) { return new Builder(); }
    """,
    "dev.idroid.panel.Installer": """
        public static boolean checkNetwork(android.content.Context c, Device d) { return true; }
    """,
    "dev.idroid.panel.NetworkLink": """
        public static boolean privateDnsActive(android.net.LinkProperties l) { return false; }
    """,
}

PROBE = """
package dev.idroid.panel;

import android.system.ErrnoException;
import android.system.OsConstants;

public final class Probe {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // 1. EINTR before any data must retry immediately without sleeping and return "+++".
        {
            int[] calls = {0};
            int[] sleeps = {0};
            String got = NetworkCheck.readReport((buf, off, len) -> {
                if (calls[0]++ < 2) throw new ErrnoException("read", OsConstants.EINTR);
                buf[off] = '+';
                buf[off + 1] = '+';
                buf[off + 2] = '+';
                return 3;
            }, () -> 1000L, ms -> sleeps[0]++, () -> true);
            check("+++".equals(got), "expected +++, got " + got);
            check(calls[0] == 3, "expected 3 read calls, got " + calls[0]);
            check(sleeps[0] == 0, "expected no sleep on EINTR/immediate completion, got " + sleeps[0]);
        }

        // 2. EINTR between partial reads must preserve bytes already read.
        {
            int[] step = {0};
            int[] sleeps = {0};
            String got = NetworkCheck.readReport((buf, off, len) -> {
                int s = step[0]++;
                if (s == 0) { check(off == 0 && len == 3, "bad first slice"); buf[off] = '+'; return 1; }
                if (s == 1) throw new ErrnoException("read", OsConstants.EINTR);
                if (s == 2) { check(off == 1 && len == 2, "bad second slice"); buf[off] = '+'; return 1; }
                if (s == 3) { check(off == 2 && len == 1, "bad third slice"); return 0; }
                if (s == 4) throw new ErrnoException("read", OsConstants.EINTR);
                check(off == 2 && len == 1, "bad fourth slice");
                buf[off] = '+';
                return 1;
            }, () -> 1000L, ms -> sleeps[0]++, () -> true);
            check("+++".equals(got), "expected +++, got " + got);
            check(sleeps[0] == 3, "expected 3 sleeps after 3 incomplete reads, got " + sleeps[0]);
        }

        // 3. Repeated EINTR must still stop at the deadline and return bytes collected so far.
        {
            long[] now = {0L};
            int[] calls = {0};
            String got = NetworkCheck.readReport((buf, off, len) -> {
                calls[0]++;
                now[0] += 6000L;
                if (calls[0] == 1) {
                    buf[off] = '+';
                    return 1;
                }
                throw new ErrnoException("read", OsConstants.EINTR);
            }, () -> now[0], ms -> now[0] += ms, () -> true);
            check("+".equals(got), "expected partial '+', got " + got);
            check(calls[0] == 4, "expected deadline to cap retries, got " + calls[0]);
        }

        // 4. Device switch after EINTR must return null immediately.
        {
            boolean[] same = {true};
            int[] calls = {0};
            String got = NetworkCheck.readReport((buf, off, len) -> {
                calls[0]++;
                same[0] = false;
                throw new ErrnoException("read", OsConstants.EINTR);
            }, () -> 0L, ms -> {}, () -> same[0]);
            check(got == null, "expected null after device switch, got " + got);
            check(calls[0] == 1, "expected 1 read before aborting, got " + calls[0]);
        }

        // 5. Non-EINTR ErrnoException must propagate without retrying.
        {
            int[] calls = {0};
            boolean threw = false;
            try {
                NetworkCheck.readReport((buf, off, len) -> {
                    calls[0]++;
                    throw new ErrnoException("read", OsConstants.EIO);
                }, () -> 0L, ms -> {}, () -> true);
            } catch (ErrnoException e) {
                threw = e.errno == OsConstants.EIO;
            }
            check(threw && calls[0] == 1, "expected immediate EIO propagation");
        }

        // 6. InterruptedIOException from Os.read must retry without aborting or sleeping.
        {
            int[] calls = {0};
            int[] sleeps = {0};
            String got = NetworkCheck.readReport((buf, off, len) -> {
                if (calls[0]++ == 0) throw new java.io.InterruptedIOException("interrupted");
                buf[off] = 'B';
                return 1;
            }, () -> 0L, ms -> sleeps[0]++, () -> true);
            check("B".equals(got) && calls[0] == 2 && sleeps[0] == 0,
                    "expected InterruptedIOException retry, got " + got);
        }

        System.out.println("NetworkCheck EINTR tests passed");
    }
}
"""


class NetworkCheckTest(unittest.TestCase):
    def test_read_report_retries_eintr(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            stubs = root / "stubs"
            classes = root / "classes"
            classes.mkdir()
            for name, body in STUBS.items():
                if name in ("android.app.Activity", "android.system.ErrnoException"):
                    continue
                write_stub(stubs, name, body)
            (stubs / "android/app").mkdir(parents=True, exist_ok=True)
            (stubs / "android/app/Activity.java").write_text(
                "package android.app;\n"
                "public class Activity extends android.content.Context {\n"
                "    public boolean isDestroyed() { return false; }\n"
                "    public boolean isFinishing() { return false; }\n"
                "}\n",
                encoding="utf-8",
            )
            (stubs / "android/system").mkdir(parents=True, exist_ok=True)
            (stubs / "android/system/ErrnoException.java").write_text(
                "package android.system;\n"
                "public final class ErrnoException extends Exception {\n"
                "    public final int errno;\n"
                "    public ErrnoException(String fn, int errno) { super(fn + \":\" + errno); this.errno = errno; }\n"
                "}\n",
                encoding="utf-8",
            )
            probe = root / "Probe.java"
            probe.write_text(PROBE, encoding="utf-8")
            worktree_panel = Path(__file__).resolve().parents[2] / "app/src/dev/idroid/panel"
            sources = [
                str(worktree_panel / "NetworkCheck.java"),
                str(worktree_panel / "NetworkReport.java"),
                str(probe),
                *(str(p) for p in sorted(stubs.rglob("*.java"))),
            ]
            subprocess.run(
                ["javac", "--release", "8", "-Xlint:all", "-Xlint:-options", "-d", str(classes), *sources],
                check=True,
                capture_output=True,
                text=True,
            )
            run = subprocess.run(
                ["java", "-cp", str(classes), "dev.idroid.panel.Probe"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("NetworkCheck EINTR tests passed", run.stdout)


if __name__ == "__main__":
    unittest.main()
