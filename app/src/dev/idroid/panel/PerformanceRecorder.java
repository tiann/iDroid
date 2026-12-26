// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.ActivityManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.view.Display;
import android.view.WindowManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A recording of the panel: what gpu-host writes each second while it runs, and which of this
 * app's own processes were using the processor meanwhile.
 *
 * Off until the user starts one, and one at a time. The mark in files/ is the whole state, so
 * a recording outlives the settings screen that started it, and a process that died mid-run
 * leaves no half report behind. Nothing is uploaded: the record is a file this app writes and
 * the user copies.
 *
 * The clock is the sample's own: a tick reads only the bytes the log grew by since the last
 * one, so a two-hour recording costs the same as a one-minute one per tick, and nothing here
 * holds a list that grows with the length.
 */
final class PerformanceRecorder {
    private static final String MARK = "perf-recording";
    private static final String CHOSEN = "perf_minutes";
    private static final String REPORT = "perf-report";
    private static final String LOG = "gpu-host.log";
    private static final long TICK_MS = 1000;
    /** The lengths the page offers, in minutes. */
    static final int[] MINUTES = {1, 5, 10, 15, 30, 60, 120};
    static final int DEFAULT_MINUTES = 5;

    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static Run run;

    private PerformanceRecorder() { }

    /** One recording, from the tick that started it to the one that ends it. */
    private static final class Run {
        final Context context;
        final int minutes;
        final long startedAt, endsAt;
        final PerformanceReport.Totals totals = new PerformanceReport.Totals();
        final Map<String, Long> cpuAtStart;
        final int cpus;
        RandomAccessFile log;
        long logAt;
        /** The last line of a read that no newline ended yet: a tick can cut a line in two. */
        String carry = "";
        int thermalStart;
        final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (run != Run.this) return;
                read();
                if (SystemClock.elapsedRealtime() >= endsAt) {
                    finish(false);
                    return;
                }
                handler.postDelayed(this, TICK_MS);
            }
        };

        Run(Context context, int minutes) {
            this.context = context;
            this.minutes = minutes;
            this.startedAt = SystemClock.elapsedRealtime();
            this.endsAt = startedAt + minutes * 60_000L;
            this.cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
            this.cpuAtStart = guestTicks();
            this.thermalStart = thermal(context);
            try {
                File file = new File(Kernel.home(context), LOG);
                log = new RandomAccessFile(file, "r");
                // From the end, not a window back: the record is of the seconds this run
                // covers, and a window of older samples would be counted as if they were its.
                logAt = log.length();
                log.seek(logAt);
            } catch (IOException e) {
                log = null;   // no GPU host: the panel link's frames are counted by the page instead
            }
        }

        /** The bytes the log grew by, as the lines they hold. */
        void read() {
            if (log == null) return;
            try {
                long end = log.length();
                if (end <= logAt) return;   // rotated or truncated: nothing new to read
                if (end - logAt > 1024 * 1024) logAt = end - 1024 * 1024;
                byte[] buf = new byte[(int) (end - logAt)];
                log.seek(logAt);
                log.readFully(buf);
                logAt = end;
                String chunk = carry + new String(buf, "UTF-8");
                int cut = PerformanceReport.completeLength(chunk);
                if (cut == 0) {
                    carry = chunk;   // no line ended yet: the next read completes it
                    return;
                }
                carry = chunk.substring(cut);
                List<String> lines = new ArrayList<>();
                Collections.addAll(lines, chunk.substring(0, cut).split("\n"));
                PerformanceReport.Totals t = PerformanceReport.totals(lines);
                totals.displaySeconds += t.displaySeconds;
                totals.frames += t.frames;
                totals.asked += t.asked;
                totals.released += t.released;
                totals.dropped += t.dropped;
                totals.waits += t.waits;
                totals.swapSeconds += t.swapSeconds;
                totals.swapFrames += t.swapFrames;
                totals.waitMs += t.waitMs;
                totals.copyMs += t.copyMs;
                totals.releaseMs += t.releaseMs;
            } catch (IOException e) {
                log = null;
            }
        }

        void finish(boolean cancelled) {
            if (run != Run.this) return;
            read();
            run = null;
            handler.removeCallbacks(tick);
            if (log != null) {
                try {
                    log.close();
                } catch (IOException ignored) {
                    // the record is what was read; a close that failed changes nothing in it
                }
            }
            long elapsed = SystemClock.elapsedRealtime() - startedAt;
            if (!cancelled && elapsed < 2000) {
                clear(context);   // nothing to say, and a report of nothing helps no one
                return;
            }
            PerformanceReport.Facts facts = facts(context, elapsed);
            String text = PerformanceReport.text(totals, facts);
            try {
                java.io.FileOutputStream out = new java.io.FileOutputStream(
                        new File(Kernel.home(context), REPORT));
                try {
                    out.write(text.getBytes("UTF-8"));
                } finally {
                    out.close();
                }
            } catch (IOException e) {
                android.util.Log.w("iDroid", "cannot keep the performance report", e);
            }
            clear(context);
        }

        PerformanceReport.Facts facts(Context c, long elapsedMs) {
            PerformanceReport.Facts f = new PerformanceReport.Facts();
            Device device = Device.current(c);
            f.app = UpdateCheck.currentVersion(c);
            f.android = Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : "";
            f.model = Build.MODEL != null ? Build.MODEL : "";
            f.guest = device.name;
            f.build = device.version + " (" + device.build + ")";
            f.driver = driver(c);
            f.path = DisplayLink.LOADED ? "GPU" : "CPU/link";
            f.panelHz = panelHz(c);
            f.thermal = Math.max(thermalStart, thermal(c));
            ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
            c.getSystemService(ActivityManager.class).getMemoryInfo(m);
            f.freeMiB = m.availMem >> 20;
            f.totalMiB = m.totalMem >> 20;
            f.minutes = minutes;
            f.recordedMs = Math.min(elapsedMs, minutes * 60_000L);
            SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.US);
            long wall = System.currentTimeMillis();
            f.when = hm.format(new Date(wall - elapsedMs)) + " to " + hm.format(new Date(wall));
            f.busy.addAll(busy(this, elapsedMs));
            Usage usage = usage(c, wall - elapsedMs);
            f.foreground = usage.foreground;
            f.foregroundPercent = usage.percent;
            return f;
        }
    }

    /** Whether a recording is running now. */
    static boolean recording(Context c) {
        return new File(Kernel.home(c), MARK).exists();
    }

    /**
     * The length the next recording will run for: the last one the user picked, and the
     * default until they pick one. A stored value that is not one of the lengths the page
     * offers is not trusted, so the row can never show a length nothing would record.
     */
    static int chosen(Context c) {
        int v = c.getSharedPreferences("panel", Context.MODE_PRIVATE).getInt(CHOSEN, DEFAULT_MINUTES);
        for (int m : MINUTES) if (m == v) return m;
        return DEFAULT_MINUTES;
    }

    static void choose(Context c, int minutes) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putInt(CHOSEN, minutes).apply();
    }

    /** The length the running recording was started with, or the default. */
    static int minutes(Context c) {
        File mark = new File(Kernel.home(c), MARK);
        try (BufferedReader r = new BufferedReader(new FileReader(mark))) {
            String first = r.readLine();
            if (first != null) return Integer.parseInt(first.trim());
        } catch (IOException | NumberFormatException ignored) {
            // no mark, or one this build cannot read: the default is still a recording's length
        }
        return DEFAULT_MINUTES;
    }

    /** The last finished report, or null when there is none. */
    static String lastReport(Context c) {
        File file = new File(Kernel.home(c), REPORT);
        if (!file.exists()) return null;
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            StringBuilder b = new StringBuilder();
            for (String line; (line = r.readLine()) != null; ) b.append(line).append('\n');
            return b.toString();
        } catch (IOException e) {
            return null;
        }
    }

    static void deleteReport(Context c) {
        new File(Kernel.home(c), REPORT).delete();
    }

    /** Starts a recording of {@code minutes}, replacing one that is already running. */
    static void start(Context c, int minutes) {
        stop();
        Context app = c.getApplicationContext();
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(new File(Kernel.home(app), MARK));
            try {
                out.write((minutes + "\n").getBytes("UTF-8"));
            } finally {
                out.close();
            }
        } catch (IOException e) {
            android.util.Log.w("iDroid", "cannot start a performance recording", e);
            return;
        }
        run = new Run(app, minutes);
        handler.postDelayed(run.tick, TICK_MS);
    }

    /** Stops a recording early, keeping what it has. */
    static void stop() {
        Run r = run;
        if (r != null) r.finish(true);
    }

    /**
     * The process that starts the app finishes a recording this one left behind: a mark with
     * no sampler behind it is a run the app did not survive, and it is dropped, not faked.
     */
    static void settle(Context c) {
        File mark = new File(Kernel.home(c), MARK);
        if (mark.exists() && run == null) mark.delete();
    }

    private static void clear(Context c) {
        new File(Kernel.home(c), MARK).delete();
    }

    private static int thermal(Context c) {
        if (Build.VERSION.SDK_INT < 29) return 0;
        return c.getSystemService(PowerManager.class).getCurrentThermalStatus();
    }

    private static int panelHz(Context c) {
        WindowManager wm = c.getSystemService(WindowManager.class);
        if (wm == null) return 0;
        Display display = wm.getDefaultDisplay();
        if (display == null) return 0;
        Display.Mode mode = display.getMode();
        float hz = mode != null ? mode.getRefreshRate() : display.getRefreshRate();
        return hz > 0 ? Math.round(hz) : 0;
    }

    private static String driver(Context c) {
        List<String> record = Kernel.lines(new File(Kernel.home(c), Gpu.DRIVER));
        return record.isEmpty() ? "" : record.get(0).trim();
    }

    /** This uid's processes and their processor time, in clock ticks. */
    private static Map<String, Long> guestTicks() {
        Map<String, Long> out = new HashMap<>();
        File[] all = new File("/proc").listFiles();
        if (all == null) return out;
        int uid = Process.myUid();
        for (File dir : all) {
            int pid;
            try {
                pid = Integer.parseInt(dir.getName());
            } catch (NumberFormatException e) {
                continue;
            }
            // One stat per entry, never a readlink at each: most of a phone's /proc is other
            // apps' processes, whose exe this uid cannot read (Kernel.java's scan says the same).
            try {
                if (Os.stat(dir.getPath()).st_uid != uid) continue;
                String name = name(pid);
                if (name == null) continue;
                long ticks = ticks(pid);
                if (ticks < 0) continue;
                Long had = out.get(name);
                out.put(name, had == null ? ticks : had + ticks);
            } catch (ErrnoException | RuntimeException e) {
                // not ours, or gone between the listing and the read
            }
        }
        return out;
    }

    private static String name(int pid) {
        try {
            String exe = Os.readlink("/proc/" + pid + "/exe");
            // Linux keeps the name of a replaced binary: an upgraded APK's orphans still name
            // themselves (Kernel.exePath strips the same suffix for the same reason).
            String deleted = " (deleted)";
            if (exe.endsWith(deleted)) exe = exe.substring(0, exe.length() - deleted.length());
            int slash = exe.lastIndexOf('/');
            String base = slash >= 0 ? exe.substring(slash + 1) : exe;
            return base.isEmpty() ? null : base;
        } catch (ErrnoException | RuntimeException e) {
            return null;
        }
    }

    private static long ticks(int pid) {
        try {
            String stat = new String(java.nio.file.Files.readAllBytes(
                    new File("/proc/" + pid + "/stat").toPath()), java.nio.charset.StandardCharsets.US_ASCII);
            int rparen = stat.lastIndexOf(')');
            if (rparen < 0) return -1;
            String[] fields = stat.substring(rparen + 2).trim().split("\\s+");
            if (fields.length < 13) return -1;
            return Long.parseLong(fields[11]) + Long.parseLong(fields[12]);
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    /** The busiest of this app's processes over the run, as a share of the whole device. */
    private static List<PerformanceReport.Busy> busy(Run r, long elapsedMs) {
        List<PerformanceReport.Busy> out = new ArrayList<>();
        if (r == null || elapsedMs < 1000) return out;
        Map<String, Long> now = guestTicks();
        int cpus = r.cpus;
        List<PerformanceReport.Busy> all = new ArrayList<>();
        for (Map.Entry<String, Long> e : now.entrySet()) {
            Long before = r.cpuAtStart.get(e.getKey());
            if (before == null) continue;   // started during the run: no baseline to subtract
            long delta = e.getValue() - before;
            if (delta <= 0) continue;
            // 100 ticks a second on Android, over every processor the device has.
            int percent = (int) Math.round(100.0 * delta / (100.0 * (elapsedMs / 1000.0) * cpus));
            if (percent > 0) all.add(new PerformanceReport.Busy(e.getKey(), percent));
        }
        Collections.sort(all, new Comparator<PerformanceReport.Busy>() {
            @Override
            public int compare(PerformanceReport.Busy a, PerformanceReport.Busy b) {
                return b.percent - a.percent;
            }
        });
        for (int i = 0; i < all.size() && i < 3; i++) out.add(all.get(i));
        return out;
    }

    /** What the Android app on screen was, when the user allowed usage access. */
    static final class Usage {
        String foreground;
        int percent = -1;
    }

    /**
     * The app in front during the run, and how much of it iDroid itself was in front. Usage
     * access names the app on screen; it does not give that app's processor time, which no
     * app can read of another. Without the grant this answers nothing and the record says so.
     */
    private static Usage usage(Context c, long fromWallMs) {
        Usage out = new Usage();
        try {
            UsageStatsManager usm = (UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) return out;
            long now = System.currentTimeMillis();
            UsageEvents events = usm.queryEvents(fromWallMs, now);
            if (events == null) return out;
            UsageEvents.Event e = new UsageEvents.Event();
            String current = null;
            long at = fromWallMs;
            Map<String, Long> time = new HashMap<>();
            while (events.hasNextEvent()) {
                events.getNextEvent(e);
                if (e.getEventType() != UsageEvents.Event.MOVE_TO_FOREGROUND) continue;
                if (current != null) time.merge(current, e.getTimeStamp() - at, Long::sum);
                current = e.getPackageName();
                at = e.getTimeStamp();
            }
            if (current != null) time.merge(current, now - at, Long::sum);
            if (time.isEmpty()) return out;
            String top = null;
            long topMs = 0, mine = 0;
            for (Map.Entry<String, Long> entry : time.entrySet()) {
                if (entry.getValue() > topMs) {
                    topMs = entry.getValue();
                    top = entry.getKey();
                }
                if (c.getPackageName().equals(entry.getKey())) mine += entry.getValue();
            }
            if (top == null || topMs <= 0) return out;
            out.foreground = top.equals(c.getPackageName()) ? null : label(c, top);
            out.percent = (int) Math.round(100.0 * mine / Math.max(1, now - fromWallMs));
            if (out.foreground == null) out.percent = -1;   // iDroid itself: the record already says so
        } catch (RuntimeException e) {
            return out;   // no usage access, or a manager that is not there
        }
        return out;
    }

    private static String label(Context c, String pkg) {
        try {
            android.content.pm.PackageManager pm = c.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
            return pkg;
        }
    }
}
