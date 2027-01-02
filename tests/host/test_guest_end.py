# SPDX-License-Identifier: GPL-3.0-or-later
"""Let real child processes end under Kernel's end watchers and look at who is told of what."""

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
PANEL = ROOT / "app/src/dev/idroid/panel"


def block(source, signature):
    start = source.index(signature)
    end = source.index("{", start) + 1
    depth = 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[start:end]


REAL = [
    "interface EndListener ",
    "enum End ",
    "static End takeEnd(",
    "private static void watchEnd(",
    "static final class DisplayFailure ",
    "static DisplayFailure displayFailure(",
    "private static void watchDisplay(",
    "private static synchronized void displayEnded(",
    "private static synchronized boolean guestEnded(",
    "private static synchronized void guestFailed(",
    "private static void watchReattached(",
    "private static final class Reattached ",
    "static void shown(",
    "private static boolean runsWithoutHandle(",
    "private static void reattach(",
    "static synchronized void shutdown(",
    "private static void powerOff(",
    "private static void stopDevice(",
    "static synchronized void restartPhone(",
]

STUBS = {
    "android/content/Context.java": "package android.content; public class Context {}",
    "android/util/Log.java": """package android.util;
        public class Log {
            public static int i(String t, String m) { return 0; }
            public static int e(String t, String m) { return 0; }
            public static int w(String t, String m) { return 0; }
        }""",
    "android/os/SystemClock.java": """package android.os;
        public class SystemClock {
            public static volatile long now = -1;
            public static long elapsedRealtime() { return now >= 0 ? now : System.nanoTime() / 1000000; }
            public static volatile boolean held;  // a watcher between two looks
            public static void sleep(long ms) {
                try { do Thread.sleep(Math.min(ms, 5)); while (held); } catch (InterruptedException e) { throw new AssertionError(e); }
            }
        }""",
    "dev/idroid/panel/Stubs.java": """package dev.idroid.panel;
        import android.content.Context;
        class BackgroundService { static volatile boolean running; static void stop() { running = false; } }
        class WifiLink { static void stop() {} }
        class NativeStopwatch { static void stop() {} }
        class Gpu { static final String HOST = "host"; }
        class LogShare {
            static final String LOST_GPU = "lost";
            static void saveTail(java.io.File dir, String src, String dst) { Kernel.did.add("saved"); }
        }
        class ExitReport { static void finish() {} }
        class TorchLink { static void turnOff() {} }
        class HomeReady { static volatile boolean marker; static boolean isSince(Context c, long ms) { return marker; } }
        class PanelLink {
            static final int POWER = 0x57504449, SENSOR_RATE = 0x52534449, FRAME = 0x42464449;
        }
        class HostSocket implements java.io.Closeable {
            static byte[] reply;
            static int opens;
            static HostSocket connect(java.io.File path) { opens++; return new HostSocket(); }
            void setSoTimeout(int millis) {}
            java.io.InputStream getInputStream() { return new java.io.ByteArrayInputStream(reply); }
            public void close() {}
        }
        enum Device { PHONE, WATCH, VISION;
            static java.io.File dir;
            java.io.File home(Context c) { return dir; }
            static Device now = PHONE; static Device current(Context c) { return now; }
            boolean iphone() { return this == PHONE; } }""",
}

KERNEL = r"""package dev.idroid.panel;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.nio.file.Files;
import java.util.List;

final class Kernel {
    static final String TAG = "test";
    static final int HALT_STATUS = 'H', RESTART_STATUS = 'R';
    static Process process;
    static boolean shuttingDown;
    static DisplayFailure failedDisplay;
    enum State { RUNNING, FAILED }
    static State bootResult = State.RUNNING;
    static final long PHANTOM_SETTLE_MS = 10;
    static File home(Context c) { return null; }
    static final java.util.EnumMap<Device, BootWait.DisplayRecovery> displayRecovery =
            new java.util.EnumMap<>(Device.class);
    static volatile int generation;
    static final Object bootLock = new Object(), exitLock = new Object();
    static int analyzedBoot, phantomKilledBoot;
    static volatile BootStats stats;
    static Reattached reattached;
    static volatile int shownBoot = -1;
    static String activeMacPanelSpec;
    static File lastMacPanelFile;
    static volatile EndListener onEnd;

    // What the watchers do to the system, in order.
    static final List<String> did = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    static volatile boolean phantomKill, launchd, question;
    static volatile Runnable meanwhile;
    static void closeVideo() {}
    static boolean hasFirmware(Context c) { return true; }
    static void switchTo(Context c, Device d) { did.add("switch"); }
    static void stopForBoot(Context c) { did.add("shutdown, the companion too"); }
    static void awaitPanelGone(Context c) { did.add("await"); }
    static State boot(Context c) { did.add("boot"); return bootResult; }
    static void killAll(boolean others, boolean watch) { did.add("kill " + others + " " + watch); }
    static String why(Context c) { return "why"; }
    static boolean inspectUnexpectedExit(Context c, Process p, int boot, int status) {
        if (meanwhile != null) meanwhile.run();
        return phantomKill;
    }
    // launchd is 42. A child of its, 43, outlives it and answers the panel.
    static boolean panelAnswers(Context c) { return true; }
    static long[] findInitialIkernelIdentity(Context c) { return launchd ? new long[]{42, 7} : new long[]{43, 8}; }
    static boolean initialIkernelAlive(int pid, long start) { return pid == 43 || launchd; }

    __REAL__

    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what + ": " + did); }

    static Process start(String script) throws Exception {
        synchronized (Kernel.class) {
            did.clear();
            BackgroundService.running = true;
            HomeReady.marker = phantomKill = false;
            meanwhile = null;
            stats = new BootStats(1, 0);
            return process = new ProcessBuilder("/bin/sh", "-c", "read line; " + script).start();
        }
    }

    static void end(Process p) throws Exception { p.getOutputStream().write('\n'); p.getOutputStream().close(); }

    // Every watcher publishes that it looked at its boot; what follows needs the class's lock.
    static void settled(int boot) throws Exception {
        synchronized (exitLock) {
            long until = System.nanoTime() + 5_000_000_000L;
            while (analyzedBoot < boot) {
                check(System.nanoTime() < until, "no watcher for boot " + boot);
                exitLock.wait(100);
            }
        }
        for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().startsWith("ikernel-")) t.join(5000);
    }

    /** A boot whose first process ends with `script`, after `between` ran beside it. */
    static void run(File marker, String script, Runnable between, String... expected) throws Exception {
        Process p = start(script);
        int boot;
        synchronized (bootLock) { boot = ++generation; }
        watchEnd(new Context(), p, marker, boot);
        between.run();
        end(p);
        settled(boot);
        check(did.equals(java.util.Arrays.asList(expected)), script + ", expected " + java.util.Arrays.asList(expected));
    }

    static void reattached(File marker, Runnable between, String... expected) throws Exception {
        synchronized (Kernel.class) {
            did.clear();
            BackgroundService.running = launchd = true;
            HomeReady.marker = false;
            process = null;
            stats = null;
            check(runsWithoutHandle(new Context()), "a running system was not found");
            reattach(new Context(), marker);
        }
        between.run();
        launchd = false;
        for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().startsWith("ikernel-")) t.join(5000);
        check(did.equals(java.util.Arrays.asList(expected)), "reattached, expected " + java.util.Arrays.asList(expected));
    }

    static void display(File marker, Runnable between, String... expected) throws Exception {
        display(marker, 137, between, expected);
    }

    static void display(File marker, int status, Runnable between, String... expected) throws Exception {
        Process child = start("exit 0");
        Process host = new ProcessBuilder("/bin/sh", "-c", "read line; exit " + status).start();
        try {
            watchDisplay(new Context(), host, child, marker, ++generation);
            between.run();
            end(host);
            for (Thread t : Thread.getAllStackTraces().keySet())
                if (t.getName().equals("gpu-host-end")) t.join(5000);
            check(did.equals(java.util.Arrays.asList(expected)), "GPU host exit");
        } finally {
            host.destroyForcibly();
            child.destroyForcibly();
            Files.deleteIfExists(marker.toPath());
        }
    }

    // Drive the actual panel probe with a guest IDFB, independently of the Android UI.
    static final class Panel {
        final Object lock = new Object(), frame = null, externalHolder = null;
        final PanelLink link = new PanelLink();
        final BootStats stats = Kernel.stats;
        boolean connected = true, panelOn = true, surfaceReady = true, visionSceneStarted = true, failed;
        long connectedAt, splashStart;
        final Runnable visionProbe = this::probeVisionScene;
        final java.util.concurrent.BlockingQueue<Runnable> callbacks = new java.util.concurrent.LinkedBlockingQueue<>();
        static class DisplayLink { static boolean onScreen(Panel p) { return true; } }
        Context getContext() { return new Context(); }
        void post(Runnable r) { callbacks.add(r); }
        Runnable retry;
        long retryDelay;
        void postDelayed(Runnable r, long delay) {
            check(retry == null && delay > 0, "unexpected probe schedule");
            retryDelay = delay;
            retry = r;
        }
        __PROBE__

        void poll() {
            Runnable next = retry;
            retry = null;
            if (next == null) probeVisionScene();
            else {
                SystemClock.now += retryDelay;
                next.run();
            }
        }

        void reply(byte[] packet, boolean stale) {
            reply(packet, () -> { if (stale) connectedAt++; });
        }

        void reply(byte[] packet, Runnable beforeDelivery) {
            HostSocket.reply = packet;
            poll();
            if (retry != null) return;  // launcher absent, no scanout worker
            try {
                Runnable done = callbacks.poll(5, java.util.concurrent.TimeUnit.SECONDS);
                check(done != null, "panel probe never finished");
                beforeDelivery.run();
                done.run();
            } catch (InterruptedException e) { throw new AssertionError(e); }
        }
    }

    static byte[] picture(boolean detail) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(48 + 64 * 64 * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putInt(PanelLink.POWER).putInt(1).putLong(0);
        b.putInt(PanelLink.SENSOR_RATE).putLong(0).putInt(0);
        b.putInt(PanelLink.FRAME).putInt(64).putInt(64).putInt(1);
        for (int i = 0; i < 64 * 64; ++i)
            b.putInt((i << 24) | (detail && (i & 8) != 0 ? 0x00ffffff : 0));
        return b.array();
    }

    static void restarted(String... expected) {
        did.clear();
        restartPhone(new Context());
        check(did.equals(java.util.Arrays.asList(expected)), "the app's restart, expected " + java.util.Arrays.asList(expected));
    }

    static void mark(File marker, String word) {
        try {
            Files.write(marker.toPath(), word.getBytes("US-ASCII"));
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    public static void main(String[] args) throws Exception {
        File marker = new File(args[0], "ikernel.reboot");
        Runnable nothing = () -> {};
        EndListener activity = new EndListener() {
            @Override public void onEnd(boolean restart) { did.add(restart ? "restarted" : "off"); }
            @Override public boolean asksFirst() { return question; }
            @Override public void onFailure(boolean ran, boolean phantom, String why) {
                did.add((ran ? "stopped" : "did not start") + (phantom ? ", phantom" : ", " + why));
            }
        };
        onEnd = activity;

        run(marker, "exit 5", nothing, "did not start, why", "kill true false");
        check(!BackgroundService.running && process != null, "the service outlived iOS, or the handle did not");
        run(marker, "exit 0", nothing, "did not start, why", "kill true false");
        run(marker, "kill -9 $$", () -> stats.show(), "stopped, why", "kill true false");
        run(marker, "kill -9 $$", () -> HomeReady.marker = true, "stopped, why", "kill true false");
        run(marker, "exit 5", () -> phantomKill = true, "did not start, phantom", "kill true false");
        Device.now = Device.WATCH;
        run(marker, "exit 5", nothing, "did not start, why", "kill false true");
        Device.now = Device.PHONE;

        // iOS asked for it, in the file or in launchd's status.
        run(marker, "exit 72", nothing, "shutdown, the companion too", "off");
        run(marker, "exit 82", nothing, "shutdown, the companion too", "await", "restarted");
        run(marker, "exit 1", () -> mark(marker, "halt\n"), "shutdown, the companion too", "off");
        check(!marker.exists(), "the marker was left to the next boot");

        // The user asked for it: the system was switched off, or another boot took its place ...
        run(marker, "exit 137", () -> { synchronized (Kernel.class) { process = null; } });
        run(marker, "exit 137", () -> { synchronized (bootLock) { ++generation; } });
        check(BackgroundService.running, "an earlier boot's end stopped the service of this one");
        // ... or did so while the end was still being looked at.
        run(marker, "exit 137", () -> meanwhile = () -> { synchronized (bootLock) { ++generation; } });

        // No activity: nothing to say, and the next one boots. A restart boots here.
        onEnd = null;
        run(marker, "exit 5", nothing, "kill true false");
        check(!BackgroundService.running, "the service outlived iOS in the background");
        run(marker, "exit 82", nothing, "shutdown, the companion too", "await", "boot");
        // The app's own restart boots here too, unless the activity has a question to ask first.
        restarted("switch", "boot");
        onEnd = activity;
        restarted("switch", "boot");
        question = true;
        restarted("switch");
        question = false;

        // A system an earlier app process booted has no handle, and had come up.
        // What it left behind goes, and the watch that runs beside a phone stays.
        reattached(marker, () -> HomeReady.marker = true, "stopped, why", "kill true false", "await");
        check(!BackgroundService.running, "the service outlived a reattached iOS");
        reattached(marker, () -> shown(), "stopped, why", "kill true false", "await");
        // The app process was made anew while iOS was still starting.
        reattached(marker, nothing, "did not start, why", "kill true false", "await");
        Device.now = Device.WATCH;
        reattached(marker, () -> shown(), "stopped, why", "kill false true", "await");
        Device.now = Device.PHONE;
        // The panel comes back while the system runs: the same watcher goes on, and knows what was shown.
        reattached(marker, () -> {
            synchronized (Kernel.class) {
                shown();
                int before = generation;
                reattach(new Context(), marker);
                check(generation == before, "a reconnect replaced the watcher");
            }
        }, "stopped, why", "kill true false", "await");
        // It comes back between launchd's end and the watcher's next look: no child is taken for launchd.
        reattached(marker, () -> {
            SystemClock.held = true;
            try { Thread.sleep(50); } catch (InterruptedException e) { throw new AssertionError(e); }
            synchronized (Kernel.class) {
                launchd = false;
                check(!runsWithoutHandle(new Context()), "what launchd left behind was taken for iOS");
                SystemClock.held = false;
            }
        }, "did not start, why", "kill true false", "await");
        // Switched off, with no word to the watcher.
        reattached(marker, () -> shutdown(new Context()), "shutdown, the companion too");
        reattached(marker, () -> mark(marker, "restart\n"), "shutdown, the companion too", "await", "restarted");
        reattached(marker, () -> { synchronized (bootLock) { ++generation; } });
        onEnd = activity;
        display(marker, () -> mark(marker, "halt"));
        display(marker, () -> mark(marker, "restart"));
        display(marker, () -> ++generation);
        display(marker, () -> shutdown(new Context()), "shutdown, the companion too");
        display(marker, nothing, "saved", "shutdown, the companion too", "await", "restarted");
        check(BackgroundService.running, "lost foreground service during restart");
        onEnd = null; // replacement host fails before the new Activity attaches
        display(marker, nothing, "saved", "kill true false", "await");
        check(!BackgroundService.running, "service still running after repeated failure");
        DisplayFailure card = displayFailure();
        check(card != null && card.detail.equals("host (137) · lost"), "failure not retained");
        card.leave(true);
        check(displayFailure() == card, "recreation lost failure");
        card.leave(false);
        check(displayFailure() == null, "reopen still blocked");
        onEnd = activity;
        display(marker, nothing, "saved", "kill true false", "await", "did not start, host (137) · lost");
        displayRecovery.clear();
        onEnd = null;
        display(marker, nothing, "saved", "shutdown, the companion too", "await", "boot");
        check(BackgroundService.running, "lost background service without listener");
        check(displayFailure() == null, "failure from an earlier generation");
        bootResult = State.FAILED;
        displayRecovery.clear();
        display(marker, nothing, "saved", "shutdown, the companion too", "await", "boot");
        check(!BackgroundService.running, "failed background restart retained service");

        // A GPU host lost before visionOS shows a scene must not start another boot (#6324).
        Device.now = Device.VISION;
        bootResult = State.RUNNING;
        display(marker, nothing, "saved", "kill true false", "await");
        check(!BackgroundService.running && displayFailure() != null, "background visionOS failure lost");
        onEnd = activity;
        display(marker, nothing, "saved", "kill true false", "await", "did not start, host (137) · lost");
        check(!BackgroundService.running, "service outlived a failed visionOS boot");
        Device.dir = marker.getParentFile();
        File launcher = new File(Device.dir, ".ikernel-shm/vision-launcher");
        launcher.getParentFile().mkdirs();
        byte[] scene = picture(true);
        // The 30s fallback can dismiss the splash even if the panel is still black.
        display(marker, () -> {
            stats.sample(1_000, 1, 60);
            stats.sample(31_000, 60, 60);
            check(!VisionScene.mayUncover(false, 29_999), "early splash fade");
            if (VisionScene.mayUncover(false, 30_000)) stats.show();
            check(stats.wasShown(), "timeout did not uncover the panel");
            new Panel().reply(picture(false), false);
        }, "saved", "kill true false", "await", "did not start, host (137) · lost");
        check(!displayFailure().ran, "unconfirmed visionOS lost the startup warning");
        display(marker, () -> {
            stats.show();
            new Panel().reply(scene, false);  // timeout, no launcher
        }, "saved", "kill true false", "await", "did not start, host (137) · lost");
        // Missing launcher checks stop when the boot ends or their minute expires.
        SystemClock.now = 31_000;
        display(marker, () -> {
            stats.show();
            Panel panel = new Panel();
            panel.poll();
            check(panel.retry != null, "missing launcher not checked again");
            stats.failed = true;
            panel.poll();
            check(panel.retry == null && HostSocket.opens == 0, "polling an ended boot");
        }, "saved", "kill true false", "await", "did not start, host (137) · lost");
        display(marker, () -> {
            stats.show();
            Panel panel = new Panel();
            for (int i = 0; i < 12; i++) {
                panel.poll();
                check(panel.retry != null && HostSocket.opens == 0, "launcher miss consumed a frame probe");
            }
            panel.poll();
            check(panel.retry == null && HostSocket.opens == 0, "unbounded launcher polling");
            stats.resume(SystemClock.now, 100);
            Panel resumed = new Panel();
            resumed.poll();
            check(resumed.retry == null, "reconnect reset the launcher deadline");
            mark(launcher, "");
            new Panel().reply(scene, false);
            check(stats.visionSceneShown(), "reconnect after the deadline ignored a running launcher");
        }, "saved", "shutdown, the companion too", "await", "restarted");
        displayRecovery.clear();
        Files.delete(launcher.toPath());

        // The splash timeout can precede the launcher by more than three poll intervals.
        display(marker, () -> {
            stats.show();
            Panel panel = new Panel();
            int before = HostSocket.opens;
            for (int i = 0; i < 5; i++) {
                panel.poll();
                check(panel.retry != null && HostSocket.opens == before, "waiting opened a panel socket");
            }
            mark(launcher, "");
            panel.reply(picture(false), false);
            panel.reply(picture(false), false);
            check(!stats.visionSceneShown() && panel.retry != null, "black frames confirmed a scene");
            panel.reply(scene, false);
            check(HostSocket.opens == before + 3 && stats.visionSceneShown(), "late launcher lost third picture");
        }, "saved", "shutdown, the companion too", "await", "restarted");
        displayRecovery.clear();
        // A cold boot showed Home at ~145s, long after the launcher and three black reads.
        // The GPU host then exited with status 0 while launchd was still alive.
        SystemClock.now = 2_000;
        display(marker, 0, () -> {
            stats.show();
            Panel panel = new Panel();
            int before = HostSocket.opens;
            panel.reply(picture(false), false);
            while (panel.retry != null && SystemClock.now + panel.retryDelay < 145_000) {
                check(HostSocket.opens - before < 12, "too many reads before Home");
                panel.reply(picture(false), false);
            }
            check(!stats.visionSceneShown(), "elapsed time counted as Home");
            check(panel.retry != null && SystemClock.now + panel.retryDelay < 175_000,
                    "no picture scheduled between Home and host exit");
            panel.reply(scene, false);
            check(stats.visionSceneShown() && panel.retry == null, "late Home not confirmed");
            SystemClock.now = 175_000;
        }, "saved", "shutdown, the companion too", "await", "restarted");
        displayRecovery.clear();
        check(VisionScene.mayUncover(true, 0), "launcher did not uncover the panel");
        byte[] flat = scene.clone();
        java.util.Arrays.fill(flat, 48, flat.length, (byte) 255);
        check(!VisionScene.picture(new java.io.ByteArrayInputStream(flat)), "flat white screen");
        byte[] logo = picture(false);
        for (int y = 24; y < 40; y++)
            java.util.Arrays.fill(logo, 48 + 4 * (64 * y + 24), 48 + 4 * (64 * y + 40), (byte) 255);
        check(!VisionScene.picture(new java.io.ByteArrayInputStream(logo)), "central logo");
        display(marker, () -> {
            stats.show();
            Panel panel = new Panel();
            panel.reply(picture(false), false);  // launcher running, black, alpha varies
            panel.reply(java.util.Arrays.copyOf(scene, scene.length - 1), false);  // short read
            panel.reply(scene, true);  // previous panel connection
            check(!stats.visionSceneShown(), "stale scene confirmed after reconnect");
        }, "saved", "kill true false", "await", "did not start, host (137) · lost");
        // A reconnect cannot accelerate or reset the slow reads. A clean host
        // exit after the last black picture must still leave the guest stopped.
        display(marker, 0, () -> {
            stats.show();
            int before = HostSocket.opens;
            Panel panel = new Panel();
            panel.reply(picture(false), false);
            panel.reply(picture(false), false);
            panel.reply(picture(false), false);
            SystemClock.now += 2000;
            stats.resume(SystemClock.now, 100);
            Panel resumed = new Panel();
            resumed.poll();
            check(HostSocket.opens == before + 3 && resumed.retryDelay == 18_000,
                    "reconnect bypassed the slow probe interval");
            for (int i = 0; i < 9; ++i) resumed.reply(picture(false), false);
            check(HostSocket.opens == before + 12 && resumed.retry == null && !stats.canProbeVisionScene(),
                    "black screen did not exhaust the shared budget");
        }, "saved", "kill true false", "await", "did not start, host (0) · lost");
        // A picture delivered after the boot ended or was replaced cannot authorize recovery.
        display(marker, () -> {
            stats.show();
            new Panel().reply(scene, () -> stats.failed = true);
            check(!stats.visionSceneShown(), "ended boot accepted a late picture");
        }, "saved", "kill true false", "await", "did not start, host (137) · lost");
        display(marker, () -> {
            BootStats old = stats;
            old.show();
            new Panel().reply(scene, () -> {
                stats = new BootStats(SystemClock.now, 0);
                stats.show();
            });
            check(!old.visionSceneShown() && !stats.visionSceneShown(), "stale picture survived a new boot");
        }, "saved", "kill true false", "await", "did not start, host (137) · lost");
        // The same protection holds when the panel has gone into the background.
        onEnd = null;
        display(marker, () -> {
            stats.show();
            new Panel().reply(picture(false), false);
        }, "saved", "kill true false", "await");
        check(!displayFailure().ran && !BackgroundService.running, "black background restart");
        onEnd = activity;
        // A confirmed session keeps its recovery eligibility over a panel reconnect.
        Runnable confirmed = () -> {
            stats.show();
            new Panel().reply(scene, false);
            stats.resume(34_000, 100);
            check(stats.visionSceneShown() && !stats.canProbeVisionScene(), "lost confirmed scene");
        };
        display(marker, confirmed, "saved", "shutdown, the companion too", "await", "restarted");
        display(marker, confirmed, "saved", "kill true false", "await", "stopped, host (137) · lost");
        System.out.println("guest end OK");
    }
}
"""


class GuestEndTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_who_is_told(self):
        source = (PANEL / "Kernel.java").read_text(encoding="utf-8")
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            files = dict(STUBS)
            files["dev/idroid/panel/Kernel.java"] = KERNEL.replace(
                "__REAL__", "\n\n    ".join(block(source, s) for s in REAL)).replace(
                    "__PROBE__", block((PANEL / "PanelView.java").read_text(), "private void probeVisionScene("))
            for name, text in files.items():
                path = root / "src" / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding="utf-8")
            subprocess.run(["javac", "--release", "8", "-Xlint:-options", "-encoding", "UTF-8", "-d", str(root / "classes")]
                           + [str(root / "src" / n) for n in files]
                           + [str(PANEL / n) for n in ("BootStats.java", "BootWait.java", "VisionScene.java")], check=True, timeout=60)
            subprocess.run(["java", "-cp", str(root / "classes"), "dev.idroid.panel.Kernel", d], check=True, timeout=60)


if __name__ == "__main__":
    unittest.main()
