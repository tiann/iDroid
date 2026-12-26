// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What one recording of the panel says: the numbers gpu-host already writes each second, the
 * guest processes' own CPU, and the host facts around them, turned into the text a report
 * carries and the one line that says where the time went.
 *
 * No Android type is used here on purpose. The page, the recorder and the test share this
 * class, so a report's numbers and words are decided in one place and can be checked without
 * a device.
 *
 * Two of gpu-host's own lines are read, as they are written today:
 *
 * <pre>
 * gpu-host: swaps: 52 frames, mean wait 3.10 ms, copy 1.80 ms, release 0.40 ms
 * gpu-host: the display: 61 frames to the app in 1.00 s (61 presents asked, 60 released,
 *           1 dropped, 0 waits for release, 0 held)
 * </pre>
 *
 * The first is the swap path's own split (gpu-host.cpp's SwapTimes): the producer wait before
 * a picture is ready, the copy into this app's window, and the release. The second is the
 * display path's count (display_out.hpp): what was asked for, delivered, and dropped. They
 * are read as text because a report is a thing a person reads and pastes, not a protocol.
 */
final class PerformanceReport {
    /** One second of the display path's count. */
    static final class Display {
        final int frames, asked, released, dropped, waits, held;
        final double seconds;

        Display(int frames, double seconds, int asked, int released, int dropped, int waits, int held) {
            this.frames = frames;
            this.seconds = seconds;
            this.asked = asked;
            this.released = released;
            this.dropped = dropped;
            this.waits = waits;
            this.held = held;
        }
    }

    /** One second of the swap path's times, in milliseconds. */
    static final class Swap {
        final int frames;
        final double waitMs, copyMs, releaseMs;

        Swap(int frames, double waitMs, double copyMs, double releaseMs) {
            this.frames = frames;
            this.waitMs = waitMs;
            this.copyMs = copyMs;
            this.releaseMs = releaseMs;
        }
    }

    /** A guest process's share of the processor over the recording. */
    static final class Busy {
        final String name;
        final int percent;

        Busy(String name, int percent) {
            this.name = name;
            this.percent = percent;
        }
    }

    /** The sums a run of seconds gives. */
    static final class Totals {
        int displaySeconds;
        long frames;
        int asked, released, dropped, waits;
        int swapSeconds;
        long swapFrames;
        double waitMs, copyMs, releaseMs;   // the sum of each second's mean, over its frames

        double fps() {
            return displaySeconds > 0 ? frames / (double) displaySeconds : 0;
        }

        double droppedPercent() {
            return asked > 0 ? 100.0 * dropped / asked : 0;
        }

        double meanWaitMs() {
            return swapFrames > 0 ? waitMs / swapFrames : 0;
        }

        double meanCopyMs() {
            return swapFrames > 0 ? copyMs / swapFrames : 0;
        }

        double meanReleaseMs() {
            return swapFrames > 0 ? releaseMs / swapFrames : 0;
        }
    }

    /** The one line the page shows, and the report repeats in English. */
    enum Verdict {
        /** Nothing was recorded, or too little to say anything. */
        NONE,
        /** Frames arrive late because the guest is still drawing them. */
        WAITING_ON_GUEST,
        /** Frames are ready but the copy into this app's window is what takes the time. */
        WINDOW_COPY,
        /** The guest is not asking for frames at all: not a rendering problem. */
        GUEST_IDLE,
        /** The device is hot, so the numbers say more about the heat than about the code. */
        HOT,
        /** Frame rate and waits are where they should be. */
        FINE
    }

    /**
     * Where the thresholds sit. They are the first estimate, to be moved once real reports
     * exist; they live here so that moving one is one edit and the test says what changed.
     */
    static final double WAIT_LATE_MS = 8, COPY_LATE_MS = 4, DROPPED_MUCH = 10;
    /** Below this share of the panel's own rate, the guest is not asking for frames. */
    static final double IDLE_SHARE = 0.5;

    private static final Pattern DISPLAY = Pattern.compile(
            "the display: (\\d+) frames to the app in ([0-9.]+) s \\((\\d+) presents asked, "
            + "(\\d+) released, (\\d+) dropped, (\\d+) waits for release, (\\d+) held\\)");
    private static final Pattern SWAP = Pattern.compile(
            "swaps: (\\d+) frames, mean wait ([0-9.]+) ms, copy ([0-9.]+) ms, release ([0-9.]+) ms");

    private PerformanceReport() { }

    /** One second's display count, or null for a line that is not one. */
    static Display display(String line) {
        Matcher m = DISPLAY.matcher(line);
        if (!m.find()) return null;
        try {
            return new Display(Integer.parseInt(m.group(1)), Double.parseDouble(m.group(2)),
                    Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4)),
                    Integer.parseInt(m.group(5)), Integer.parseInt(m.group(6)),
                    Integer.parseInt(m.group(7)));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** One second's swap times, or null for a line that is not one. */
    static Swap swap(String line) {
        Matcher m = SWAP.matcher(line);
        if (!m.find()) return null;
        try {
            return new Swap(Integer.parseInt(m.group(1)), Double.parseDouble(m.group(2)),
                    Double.parseDouble(m.group(3)), Double.parseDouble(m.group(4)));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The sums of the seconds in these log lines; lines of any other kind are ignored. */
    /**
     * Where a chunk's complete lines end: just past its last newline, or 0 when it holds none
     * yet. A recording reads the bytes a log grew by, and a tick can fall in the middle of the
     * line being written, so the rest is carried to the next read rather than dropped.
     */
    static int completeLength(String chunk) {
        return chunk.lastIndexOf('\n') + 1;
    }

    static Totals totals(List<String> lines) {
        Totals t = new Totals();
        for (String line : lines) {
            Display d = display(line);
            if (d != null) {
                t.displaySeconds++;
                t.frames += d.frames;
                t.asked += d.asked;
                t.released += d.released;
                t.dropped += d.dropped;
                t.waits += d.waits;
                continue;
            }
            Swap s = swap(line);
            if (s != null) {
                t.swapSeconds++;
                t.swapFrames += s.frames;
                t.waitMs += s.waitMs * s.frames;
                t.copyMs += s.copyMs * s.frames;
                t.releaseMs += s.releaseMs * s.frames;
            }
        }
        return t;
    }

    /**
     * The verdict: which of the three parts of a late frame is the one to look at, in the
     * order that decides what to do about it. Heat first, because a hot phone moves every
     * number under it; then a guest that is not asking for frames; then the wait; then the
     * copy.
     */
    static Verdict verdict(Totals t, Facts f) {
        if (t.displaySeconds < 2) return Verdict.NONE;
        if (f.thermal >= 3) return Verdict.HOT;   // PowerManager.THERMAL_STATUS_SEVERE
        double target = f.panelHz > 0 ? f.panelHz : t.asked / (double) Math.max(1, t.displaySeconds);
        if (t.asked > 0 && t.asked / (double) t.displaySeconds < target * IDLE_SHARE) {
            return Verdict.GUEST_IDLE;
        }
        if (t.meanWaitMs() >= WAIT_LATE_MS || t.droppedPercent() >= DROPPED_MUCH) {
            return Verdict.WAITING_ON_GUEST;
        }
        if (t.meanCopyMs() >= COPY_LATE_MS) return Verdict.WINDOW_COPY;
        return Verdict.FINE;
    }

    /** The report's own words for a verdict: the record is pasted into a bug report. */
    static String verdictText(Verdict v) {
        switch (v) {
            case WAITING_ON_GUEST: return "waiting on the guest before the swap";
            case WINDOW_COPY: return "waiting on the window copy";
            case GUEST_IDLE: return "the guest is not asking for frames";
            case HOT: return "the device is hot; the numbers move with it";
            case FINE: return "no problem in this window";
            default: return "not enough recorded";
        }
    }

    /** Everything around the numbers that a reader needs to judge them. */
    static final class Facts {
        String app = "", android = "", model = "";
        String guest = "", build = "";
        String driver = "", path = "GPU";
        int panelHz;
        /** PowerManager's thermal status, 0 (none) to 6 (shutdown). */
        int thermal;
        long freeMiB, totalMiB;
        /** The length asked for, and how much of it was actually recorded. */
        int minutes;
        long recordedMs;
        /** "14:32 to 14:37", the recording's own wall clock. */
        String when = "";
        /** The Android app in front during the record, or null when it was not recorded. */
        String foreground;
        int foregroundPercent = -1;
        final List<Busy> busy = new ArrayList<>();
    }

    /**
     * The report as text: fixed keys, one value each, short enough to paste into an issue.
     * Every line says what it is; nothing here is a sentence that has to be read in order.
     */
    static String text(Totals t, Facts f) {
        StringBuilder b = new StringBuilder(600);
        b.append("iDroid performance report\n");
        b.append("app ").append(none(f.app)).append(" · Android ").append(none(f.android))
                .append(" · ").append(none(f.model)).append('\n');
        b.append("guest ").append(none(f.guest)).append(" · ").append(none(f.build)).append('\n');
        b.append("render ").append(none(f.path));
        if (f.driver != null && !f.driver.isEmpty()) b.append(" · ").append(f.driver);
        if (f.panelHz > 0) b.append(" · panel ").append(f.panelHz).append(" Hz");
        b.append('\n');
        b.append(f.minutes > 0 ? f.minutes + " min" : "recorded");
        if (f.when != null && !f.when.isEmpty()) b.append(", ").append(f.when);
        if (f.foregroundPercent >= 0) b.append(", iDroid in front ").append(f.foregroundPercent).append('%');
        else b.append(", app on screen not recorded");
        b.append('\n');
        if (f.recordedMs > 0 && f.minutes > 0 && f.recordedMs < f.minutes * 60_000L - 5_000L) {
            b.append("recorded ").append(f.recordedMs / 60000).append(" of ")
                    .append(f.minutes).append(" min\n");
        }
        b.append('\n');
        if (t.displaySeconds < 2) {
            b.append("frames  not enough recorded\n");
        } else {
            b.append(String.format(Locale.US, "frames %.1f/s · asked %.0f · dropped %d (%.1f%%)%n",
                    t.fps(), t.asked / (double) t.displaySeconds, t.dropped, t.droppedPercent()));
            if (t.swapFrames > 0) {
                b.append(String.format(Locale.US, "swap   wait %.1f ms · copy %.1f ms · release %.1f ms%n",
                        t.meanWaitMs(), t.meanCopyMs(), t.meanReleaseMs()));
            } else {
                b.append("swap   no swap counted (the panel link's own frames)\n");
            }
        }
        if (!f.busy.isEmpty()) {
            b.append("busy   ");
            for (int i = 0; i < f.busy.size(); i++) {
                if (i > 0) b.append(" · ");
                b.append(f.busy.get(i).name).append(' ').append(f.busy.get(i).percent).append('%');
            }
            b.append('\n');
        }
        b.append("heat   ").append(heatName(f.thermal))
                .append(" · RAM ").append(f.freeMiB).append(" / ").append(f.totalMiB).append(" MiB free\n");
        if (f.foreground != null) b.append("screen ").append(f.foreground).append('\n');
        b.append("verdict ").append(verdictText(verdict(t, f))).append('\n');
        b.append("\nmeasured on the device, not uploaded\n");
        return b.toString();
    }

    /** PowerManager's thermal status, in the words the page's own list uses. */
    static String heatName(int status) {
        String[] names = {"None", "Light", "Moderate", "Severe", "Critical", "Emergency", "Shutdown"};
        return status >= 0 && status < names.length ? names[status] : "—";
    }

    private static String none(String s) {
        return s == null || s.isEmpty() ? "—" : s;
    }
}
