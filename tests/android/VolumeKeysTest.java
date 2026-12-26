// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** One bracketed group is one panel outbox entry. */
public final class VolumeKeysTest extends VolumeKeys {
    private boolean waiting;
    private long clock;
    private long scheduledAt = -1;
    private String events = "";

    @Override long now() { return clock; }

    @Override void delay(long ms) {
        boolean start = ms >= 0;
        if (waiting == start) throw new AssertionError("unexpected timer change");
        waiting = start;
        scheduledAt = start ? clock + ms : -1;
    }

    @Override void key(int usage, boolean down) {
        if (usage != POWER && usage != VOLUME_UP && usage != VOLUME_DOWN) throw new AssertionError(usage);
        events += (down ? "+" : "-") + (usage == POWER ? "P" : usage == VOLUME_UP ? "U" : "D");
    }

    @Override void chord(int... changes) {
        events += "[";
        for (int k : changes) key(Math.abs(k), k > 0);
        events += "]";
    }

    private void press(boolean up) { handle(up, true, false, true); }
    private void lift(boolean up) { handle(up, false, false, true); }
    private void timeout() {
        if (!waiting) throw new AssertionError("no timer");
        clock = scheduledAt;
        waiting = false;
        scheduledAt = -1;
        run();
    }

    private void expect(String expected) {
        if (waiting || !events.equals(expected)) throw new AssertionError("expected " + expected
                + ", got " + events + " waiting=" + waiting);
        events = "";
    }

    private void test() {
        for (boolean first : new boolean[]{true, false}) {
            for (boolean lifted : new boolean[]{true, false}) {
                press(first);
                press(first);  // duplicate
                press(!first);
                expect("[+P+U]");
                lift(lifted);
                expect("[-U-P]");
                press(lifted);  // still holding the other button
                lift(!lifted);
                lift(lifted);
                expect("");
            }
            press(first);
            lift(first);
            timeout();
            expect(first ? "[+U-U]" : "[+D-D]");
            for (boolean lifted : new boolean[]{true, false}) {
                press(first);
                timeout();
                expect(first ? "+U" : "+D");
                press(!first);
                expect(first ? "+P" : "[-D+U+P]");
                lift(lifted);
                expect("[-U-P]");
                lift(!lifted);
                expect("");
            }
            press(first);
            timeout();
            press(!first);
            cancel();
            expect(first ? "+U+P[-U-P]" : "+D[-D+U+P][-U-P]");
        }

        press(true);
        handle(true, false, true, true);  // canceled before the timeout
        expect("");
        press(false);
        cancel();  // lost focus before the timeout
        run();
        lift(false);
        expect("");
        press(false);
        timeout();
        cancel();
        lift(false);
        expect("+D-D");
        handle(true, true, false, false);  // no delay on a Mac
        expect("+U");
        lift(true);
        expect("-U");

        // Triple press within TRIPLE_MS (releases at 0, 210, 420 ms) emits only 6 power events.
        for (boolean up : new boolean[]{true, false}) {
            clock = 0;
            press(up); clock = 40; lift(up);
            clock = 210; press(up); clock = 250; lift(up);
            if (!waiting || scheduledAt != 490) throw new AssertionError("expected expiry at 490, got " + scheduledAt);
            clock = 420; press(up); clock = 460; lift(up);
            expect("[+P-P+P-P+P-P]");
        }

        // Releases at 0, 400, 800 ms must expire at 450 ms and never trigger a triple click.
        clock = 0; press(true); lift(true);
        clock = 400; press(true); lift(true);
        if (!waiting || scheduledAt != 450) throw new AssertionError("expected expiry at 450, got " + scheduledAt);
        timeout();
        expect("[+U-U+U-U]");
        clock = 800; press(true); lift(true);
        timeout();
        expect("[+U-U]");

        // Alternating keys flush the preceding buffered tap in order.
        clock = 0; press(true); lift(true);
        clock = 100; press(false); lift(false);
        clock = 200; press(true); lift(true);
        timeout();
        expect("[+U-U][+D-D][+U-U]");

        // Canceling a later press flushes completed taps and suppresses the triple click.
        clock = 0; press(true); lift(true);
        clock = 100; press(true); lift(true);
        clock = 200; press(true); handle(true, false, true, true);
        expect("[+U-U+U-U]");
        clock = 250; press(true); lift(true);
        timeout();
        expect("[+U-U]");

        // cancel() while buffered taps wait flushes completed taps.
        clock = 0; press(false); lift(false);
        clock = 100; cancel();
        expect("[+D-D]");
    }

    public static void main(String[] args) { new VolumeKeysTest().test(); }
}
