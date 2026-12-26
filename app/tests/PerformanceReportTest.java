// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.ArrayList;
import java.util.List;

public class PerformanceReportTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    private static final String DISPLAY =
            "gpu-host: the display: 61 frames to the app in 1.00 s (61 presents asked, 60 released, 1 dropped, 0 waits for release, 0 held)";
    private static final String SWAP =
            "gpu-host: swaps: 52 frames, mean wait 3.10 ms, copy 1.80 ms, release 0.40 ms";

    private static List<String> seconds(int count, String display, String swap) {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            lines.add(display);
            lines.add(swap);
        }
        return lines;
    }

    private static PerformanceReport.Facts facts() {
        PerformanceReport.Facts f = new PerformanceReport.Facts();
        f.app = "0.11.3";
        f.android = "15";
        f.model = "SM-S928B";
        f.guest = "iPhone 15 Pro";
        f.build = "27.2.1 (24B156)";
        f.driver = "Turnip 25.1";
        f.panelHz = 120;
        f.freeMiB = 1946;
        f.totalMiB = 7782;
        f.minutes = 5;
        f.recordedMs = 300_000;
        f.when = "14:32 to 14:37";
        f.foregroundPercent = 100;
        return f;
    }

    public static void main(String[] args) {
        // A line of the display path, as gpu-host writes it.
        PerformanceReport.Display d = PerformanceReport.display(DISPLAY);
        check(d != null && d.frames == 61 && d.asked == 61 && d.released == 60 && d.dropped == 1);
        check(Math.abs(d.seconds - 1.0) < 1e-9);

        // A line of the swap path.
        PerformanceReport.Swap s = PerformanceReport.swap(SWAP);
        check(s != null && s.frames == 52);
        check(Math.abs(s.waitMs - 3.10) < 1e-9 && Math.abs(s.copyMs - 1.80) < 1e-9
                && Math.abs(s.releaseMs - 0.40) < 1e-9);

        // Anything else is not a sample: other log lines, and the same words in another shape.
        check(PerformanceReport.display("gpu-host: the display: no image reader (5)") == null);
        check(PerformanceReport.swap("gpu-host: surface 3: the device refused its pages") == null);
        check(PerformanceReport.swap("swaps: 52 frames") == null);
        check(PerformanceReport.display("") == null);

        // A tick can fall in the middle of a line being written: the complete part is read now,
        // and the rest waits for the next read instead of being dropped with the line.
        check(PerformanceReport.completeLength("a\nb\nc") == 4);
        check(PerformanceReport.completeLength("abc") == 0);
        check(PerformanceReport.completeLength("") == 0);
        check(PerformanceReport.completeLength("x\n") == 2);

        // The sums: frames, the asked/dropped share, and the times weighted by frames.
        List<String> lines = seconds(10, DISPLAY, SWAP);
        lines.add("gpu-host: wire 2, region 512 MiB");   // ignored
        PerformanceReport.Totals t = PerformanceReport.totals(lines);
        check(t.displaySeconds == 10 && t.swapSeconds == 10);
        check(t.frames == 610 && t.asked == 610 && t.dropped == 10);
        check(Math.abs(t.fps() - 61.0) < 1e-9);
        check(Math.abs(t.droppedPercent() - 10.0 / 6.10) < 1e-9);
        check(Math.abs(t.meanWaitMs() - 3.10) < 1e-9 && Math.abs(t.meanCopyMs() - 1.80) < 1e-9);

        // Two different seconds weight their means by their own frames, not by the second.
        List<String> mixed = new ArrayList<>();
        mixed.add("gpu-host: swaps: 10 frames, mean wait 10.00 ms, copy 1.00 ms, release 0.00 ms");
        mixed.add("gpu-host: swaps: 90 frames, mean wait 2.00 ms, copy 1.00 ms, release 0.00 ms");
        PerformanceReport.Totals w = PerformanceReport.totals(mixed);
        check(Math.abs(w.meanWaitMs() - (10 * 10.0 + 90 * 2.0) / 100) < 1e-9);

        // Too little to say anything.
        PerformanceReport.Facts f = facts();
        check(PerformanceReport.verdict(PerformanceReport.totals(new ArrayList<String>()), f)
                == PerformanceReport.Verdict.NONE);
        check(PerformanceReport.verdict(PerformanceReport.totals(seconds(1, DISPLAY, SWAP)), f)
                == PerformanceReport.Verdict.NONE);

        // A guest that asks for far less than the panel can show is idle, not slow to draw.
        PerformanceReport.Totals idle = PerformanceReport.totals(seconds(10,
                "gpu-host: the display: 12 frames to the app in 1.00 s (12 presents asked, 12 released, 0 dropped, 0 waits for release, 0 held)",
                "gpu-host: swaps: 12 frames, mean wait 1.00 ms, copy 0.50 ms, release 0.10 ms"));
        check(PerformanceReport.verdict(idle, f) == PerformanceReport.Verdict.GUEST_IDLE);

        // A guest that asks for the panel's rate and gets its frames late is waiting on itself.
        PerformanceReport.Totals late = PerformanceReport.totals(seconds(10,
                "gpu-host: the display: 55 frames to the app in 1.00 s (120 presents asked, 55 released, 65 dropped, 0 waits for release, 0 held)",
                "gpu-host: swaps: 55 frames, mean wait 11.00 ms, copy 1.80 ms, release 0.40 ms"));
        check(PerformanceReport.verdict(late, f) == PerformanceReport.Verdict.WAITING_ON_GUEST);

        // Frames that are ready on time but copied slowly are the window's copy.
        PerformanceReport.Totals copy = PerformanceReport.totals(seconds(10,
                "gpu-host: the display: 118 frames to the app in 1.00 s (120 presents asked, 118 released, 2 dropped, 0 waits for release, 0 held)",
                "gpu-host: swaps: 118 frames, mean wait 2.00 ms, copy 6.50 ms, release 0.40 ms"));
        check(PerformanceReport.verdict(copy, f) == PerformanceReport.Verdict.WINDOW_COPY);

        // Heat comes before all of it: a hot phone moves every number under it.
        PerformanceReport.Facts hot = facts();
        hot.thermal = 3;
        check(PerformanceReport.verdict(copy, hot) == PerformanceReport.Verdict.HOT);

        // A good window says so.
        PerformanceReport.Totals fine = PerformanceReport.totals(seconds(10,
                "gpu-host: the display: 120 frames to the app in 1.00 s (120 presents asked, 120 released, 0 dropped, 0 waits for release, 0 held)",
                "gpu-host: swaps: 120 frames, mean wait 2.00 ms, copy 1.50 ms, release 0.30 ms"));
        check(PerformanceReport.verdict(fine, f) == PerformanceReport.Verdict.FINE);

        // The text carries the fixed keys, the numbers, and the verdict in words.
        String text = PerformanceReport.text(late, f);
        check(text.startsWith("iDroid performance report\n"));
        check(text.contains("app 0.11.3 · Android 15 · SM-S928B"));
        check(text.contains("guest iPhone 15 Pro · 27.2.1 (24B156)"));
        check(text.contains("render GPU · Turnip 25.1 · panel 120 Hz"));
        check(text.contains("5 min, 14:32 to 14:37, iDroid in front 100%"));
        check(text.contains("frames 55.0/s · asked 120 · dropped 650 (54.2%)"));
        check(text.contains("swap   wait 11.0 ms · copy 1.8 ms · release 0.4 ms"));
        check(text.contains("heat   None · RAM 1946 / 7782 MiB free"));
        check(text.contains("verdict waiting on the guest before the swap"));
        check(text.endsWith("measured on the device, not uploaded\n"));

        // A run cut short says how much of it there was, instead of claiming the whole.
        PerformanceReport.Facts cut = facts();
        cut.recordedMs = 192_000;
        check(PerformanceReport.text(fine, cut).contains("recorded 3 of 5 min"));

        // The app on screen was not recorded: the record says so rather than leaving it out.
        PerformanceReport.Facts blind = facts();
        blind.foregroundPercent = -1;
        check(PerformanceReport.text(fine, blind).contains("app on screen not recorded"));

        // The panel link's own frames are not swaps, and the record says that too.
        PerformanceReport.Totals link = PerformanceReport.totals(seconds(10, DISPLAY, ""));
        check(PerformanceReport.text(link, f).contains("no swap counted"));

        // An empty record is still a record.
        check(PerformanceReport.text(PerformanceReport.totals(new ArrayList<String>()), facts())
                .contains("frames  not enough recorded"));
    }
}
