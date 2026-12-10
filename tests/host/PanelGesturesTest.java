// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/** Checks the digitizer contract without Android or a firmware image. */
public final class PanelGesturesTest {
    static final class Sample {
        final long time;
        final int phase;
        final float x, y;
        Sample(long t, int p, float x, float y) { time = t; phase = p; this.x = x; this.y = y; }
    }
    static final class Task {
        final long time;
        final Runnable run;
        Task(long time, Runnable run) { this.time = time; this.run = run; }
    }

    private static void check(boolean backlogged) {
        long[] now = {0};
        List<Sample> samples = new ArrayList<>();
        PriorityQueue<Task> tasks = new PriorityQueue<>(Comparator.comparingLong(t -> t.time));
        PanelGestures.Touch touch = (time, phase, x, y) -> samples.add(new Sample(time, phase, x, y));
        PanelGestures.Scheduler scheduler = (delay, run) -> tasks.add(new Task(now[0] + delay, run));
        PanelGestures.back(touch, scheduler);
        require(samples.size() == 1 && samples.get(0).phase == 0, "start with only DOWN");
        while (!tasks.isEmpty()) {
            Task task = tasks.remove();
            // A busy UI thread can drain every callback together. Event timestamps must
            // still describe the intended gesture, not that burst of delivery times.
            now[0] = backlogged ? 1000 : task.time;
            task.run.run();
        }
        Sample start = samples.get(0), end = samples.get(samples.size() - 1);
        require(end.phase == 2, "release the finger");
        require(end.time > samples.get(samples.size() - 2).time, "UP follows the final MOVE");
        require(end.time >= 150 && end.time <= 400, "human-scale gesture duration");
        require(start.x == 0f && end.x > .5f,
                "cross the iOS edge and commit threshold");
        Sample previous = start;
        for (int i = 1; i < samples.size(); i++) {
            Sample s = samples.get(i);
            require(s.x >= 0 && s.x <= 1 && s.y >= 0 && s.y <= 1, "normalized coordinates");
            require(s.time >= previous.time, "ordered samples");
            require(s.x >= previous.x && s.y == start.y,
                    "move continuously in one direction");
            require(i == samples.size() - 1 || s.phase == 1, "no premature UP or repeated DOWN");
            previous = s;
        }
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        check(false);
        check(true);
        System.out.println("PASS: timed digitizer gestures, including a backlogged UI scheduler");
    }
}
