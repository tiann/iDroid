// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * iOS on this device: ikernel (the native library libikernel.so of this package, an
 * executable) running the firmware in the app's data directory, launchd first. Its
 * processes are children of the app's process and share its identity and sandbox. So is
 * the GPU's host (Gpu), started before them where the device has a GPU for it.
 */
final class Kernel {
    private static final String TAG = "iDroid";
    private static volatile Process process;  // the first ikernel process (launchd), if this app process started it

    enum State { NO_FIRMWARE, RUNNING, FAILED }

    private Kernel() { }

    static File home(Context c) {
        return c.getFilesDir();
    }

    /** Is the firmware's root file system in place (scripts/demo.sh puts it there)? */
    static boolean hasFirmware(Context c) {
        return new File(home(c), "root/sbin/launchd").exists();
    }

    /** Boots iOS unless it is running already (from this or an earlier app process). */
    static synchronized State boot(Context c) {
        if (!hasFirmware(c)) return State.NO_FIRMWARE;
        if (process != null && process.isAlive()) return State.RUNNING;
        if (panelAnswers()) return State.RUNNING;
        if (!stopGuests(c)) return State.FAILED;  // leftovers of a boot that no longer serves the panel
        File home = home(c);
        HomeReady.forget(c);  // the new system says again when its Home Screen is up
        String ikernel = c.getApplicationInfo().nativeLibraryDir + "/libikernel.so";
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(ikernel);
        cmd.add("--root");
        cmd.add(new File(home, "root").getPath());
        cmd.add("--battery-socket");
        cmd.add(BatteryLink.socketPath(c).getPath());
        GuestFiles.install(c, new File(home, "root"));  // the speaker's driver, the app installer, an 8-bit framebuffer
        java.util.List<String> gpu = Gpu.start(c, home);  // hardware rendering, where the GPU's host starts
        cmd.addAll(gpu);
        if (gpu.isEmpty()) {
            // Drawn on the CPU, going Home from an app can abort backboardd ("found !=
            // slist->end ()", push_surface, ogl-context.cpp, under
            // CA::OGL::AsynchronousNode::retain_surface), and SpringBoard starts again. It
            // depends on timing: a Pixel 6 whose shared cache traps on few PAC instructions
            // aborts every time, the same phone kept busy does not. Without Core Animation's
            // asynchronous layers the path is not taken. Like the GPU's options this is a
            // --guest-env: one of ikernel's 16, not given to the programs --only leaves out,
            // and replaced by a later one of the same name in ikernel.args.
            cmd.add("--guest-env");
            cmd.add("CA_DISABLE_ASYNCHRONOUS=1");
        }
        cmd.addAll(lines(new File(home, "ikernel.args")));
        java.util.List<String> program = lines(new File(home, "ikernel.run"));
        if (program.isEmpty()) cmd.add("/sbin/launchd"); else cmd.addAll(program);
        try {
            process = new ProcessBuilder(cmd)
                    .directory(home)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(home, "ikernel.log"))
                    .start();
            Log.i(TAG, "booted: " + ikernel);
            return State.RUNNING;
        } catch (IOException e) {
            Log.e(TAG, "cannot start ikernel", e);
            return State.FAILED;
        }
    }

    /**
     * For debugging, two files beside the root, absent normally, one argument per line:
     * ikernel.args, options for ikernel (tracing and the like), and ikernel.run, a guest
     * program and its arguments to run instead of launchd (a test, in the app's sandbox).
     * (A third, gpu-host.args, is the GPU's host's: Gpu.)
     */
    static java.util.List<String> lines(File f) {
        java.util.List<String> args = new java.util.ArrayList<>();
        if (!f.exists()) return args;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
            for (String line; (line = r.readLine()) != null; )
                if (!line.trim().isEmpty()) args.add(line.trim());
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + f, e);
        }
        return args;
    }

    /** Ends this package's guest and checks that the panel is no longer being served. */
    static synchronized boolean shutdown(Context c) {
        if (!stopGuests(c) || panelAnswers()) return false;
        process = null;
        HomeReady.forget(c);
        return true;
    }

    private static boolean panelAnswers() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", PanelLink.PORT), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Ends what a boot left and checks that it is gone. iOS's processes are killed at once (a
     * process can fork during a scan; only an empty pass confirms they have stopped, and ikernel's
     * main thread may have exited while other guest threads are alive). The GPU's host gets
     * SIGTERM, which it takes as a quiesce, writing its pipeline cache, so the next boot does not
     * compile again what this one did (seconds of stalls on a driver whose creates are slow). A
     * host that has not ended in HOST_EXIT_MS is killed.
     */
    private static boolean stopGuests(Context c) {
        String libs = c.getApplicationInfo().nativeLibraryDir + "/";
        long deadline = android.os.SystemClock.elapsedRealtime() + 15000;
        // Stop launchd first; it may otherwise restart services during the scan.
        if (process != null && process.isAlive()) process.destroyForcibly();
        java.util.List<Integer> hosts = new java.util.ArrayList<>();
        boolean quieted = false;
        do {
            String[] entries = new File("/proc").list();
            if (entries == null) return false;
            boolean found = false;
            for (String entry : entries) {
                int pid;
                try { pid = Integer.parseInt(entry); } catch (NumberFormatException e) { continue; }
                if (pid == android.os.Process.myPid()) continue;
                String dir = "/proc/" + entry;
                String exe = executable(dir);
                // ikernel's main thread may have exited while other guest threads are alive.
                if (exe == null) {
                    String[] tids = new File(dir, "task").list();
                    if (tids != null) for (String tid : tids) {
                        exe = executable(dir + "/task/" + tid);
                        if (exe != null) break;
                    }
                }
                if (exe == null || !exe.startsWith(libs)) continue;
                String name = exe.substring(libs.length());
                if (name.endsWith(" (deleted)")) name = name.substring(0, name.length() - 10);
                if (name.equals(Gpu.HOST)) {
                    if (!hosts.contains(pid)) hosts.add(pid);
                    found = true;
                    continue;
                }
                boolean ours = name.equals("libikernel.so");
                for (String program : Gpu.PROGRAMS) ours |= name.equals(program);
                if (ours) {
                    android.os.Process.killProcess(pid);
                    found = true;
                }
            }
            if (!quieted && !hosts.isEmpty()) {
                for (int pid : hosts) {
                    try {
                        Os.kill(pid, android.system.OsConstants.SIGTERM);
                    } catch (ErrnoException e) {
                        // gone
                    }
                }
                quieted = true;
                deadline = Math.max(deadline, android.os.SystemClock.elapsedRealtime() + HOST_EXIT_MS);
            }
            if (!found && (process == null || !process.isAlive())) return true;
            android.os.SystemClock.sleep(75);
        } while (android.os.SystemClock.elapsedRealtime() < deadline);
        for (int pid : hosts) {
            if (new File("/proc/" + pid).exists()) android.os.Process.killProcess(pid);
        }
        Log.w(TAG, "guest processes did not finish stopping within 15 seconds");
        return false;
    }

    private static String executable(String dir) {
        try { return Os.readlink(dir + "/exe"); }
        catch (ErrnoException e) { return null; }
    }

    /**
     * How long the GPU's host may take to write its caches and end (stopGuests): past its own quiesce
     * deadline (2.5 s, gpu-host.cpp's exit_on_sigterm), so that a quiesce that takes its whole
     * time still reaches the last write.
     */
    private static final long HOST_EXIT_MS = 3000;
}
