// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class AudioCatchUpTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    private static void test(int rate, int channels, int bits, boolean silent) throws Exception {
        int frame = channels * bits / 8;
        int fade = rate / 500, skip = rate / 10;
        byte[] buf = new byte[rate / 100 * frame];
        AudioCatchUp join = new AudioCatchUp(rate, channels, bits, buf);
        ByteBuffer data = ByteBuffer.allocate((skip + fade + 1) * frame).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < skip + fade; i++) {
            for (int ch = 0; ch < channels; ch++) {
                int sign = (i < skip ? -1 : 1) * (ch == 0 ? 1 : -1);
                if (bits == 32) data.putFloat(sign);
                else data.putShort((short) (sign * 32000));
            }
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data.array()));
        int n = join.readJoin(in, in.available(), skip * frame);
        check(n == fade * frame && in.available() == frame);
        join.blend(n, silent);
        ByteBuffer out = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < fade; i++) {
            for (int ch = 0; ch < channels; ch++) {
                double value = bits == 32 ? out.getFloat() : out.getShort() / 32000.0;
                double w = (i + 1.0) / (fade + 1);
                double expected = silent ? w : 2 * w - 1;
                check(Math.abs(value - (ch == 0 ? expected : -expected)) < .00002);
            }
        }
        // Even when all queued PCM is stale, a join must not wait for a new write
        // or consume any part of the following incomplete frame.
        for (int available = 0; available < 8 * frame; available++) {
            in = new DataInputStream(new ByteArrayInputStream(data.array(), 0, available));
            n = join.readJoin(in, available, Long.MAX_VALUE);
            check(n == available / frame / 2 * frame && in.available() == available % frame);
        }
    }

    private static void slowStart(int bits) throws Exception {
        int frame = 2 * bits / 8, ms = 48 * frame;
        byte[] buf = new byte[10 * ms];
        AudioCatchUp join = new AudioCatchUp(48000, 2, bits, buf);
        int limit = 120 * ms, keep = 40 * ms;
        for (int delay : new int[]{201, 276, 350}) {
            long written = 25 * 48; // priming silence
            join.onStart(delay, written);
            written += 10 * 48; // first socket read
            int lag = (35 + delay) * ms;
            check(join.joinBytes(lag, limit, keep, written) == 0);
            // Continuous PCM. Recover the backlog by overlapping adjacent
            // samples only, without dropping a block between the two sides.
            long previous = 25 * 48;
            for (int tick = 0; tick < 1000 && lag > 80 * ms; tick++) {
                long drop = join.joinBytes(lag, limit, keep, written);
                if (drop == 0) {
                    written += 10 * 48;
                    continue;
                }
                check(written - previous >= 40 * 48);
                previous = written;
                DataInputStream in = new DataInputStream(new ByteArrayInputStream(new byte[4 * ms]));
                int n = join.readJoin(in, in.available(), drop);
                check(drop == 2 * ms && n == drop && in.available() == 0);
                written += n / frame;
                lag -= n;
            }
            check(lag <= 80 * ms);
            check(join.joinBytes(lag, limit, keep, written) == 0);
            check(join.joinBytes(200 * ms, limit, keep, written) == 160 * ms);
        }
        // No startup backlog, a second burst and a stall beyond the bound.
        join.onStart(250, 0);
        check(join.joinBytes(50 * ms, limit, keep, 0) == 0);
        check(join.joinBytes(200 * ms, limit, keep, 0) == 160 * ms);
        join.onStart(350, 0);
        join.onStart(0, 0);
        check(join.joinBytes(200 * ms, limit, keep, 0) == 160 * ms);
        join.onStart(1000, 0);
        check(join.joinBytes(600 * ms, limit, keep, 0) == 560 * ms);
    }

    private static void syncLatency(int bits) throws Exception {
        int ms = 48 * 2 * bits / 8;
        byte[] buf = new byte[10 * ms];
        AudioCatchUp join = new AudioCatchUp(48000, 2, bits, buf);
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(new byte[276 * ms]));
        join.onStart(276, 0);
        check(join.syncLatencyMs(50, in, 250) == 250);
        check(join.joinBytes(301 * ms, 120 * ms, 40 * ms, 0) == 0);
        for (int i = 0; i < 10; i++) in.readFully(buf);
        check(join.syncLatencyMs(50, in, 250) == 226);
        long drop = join.joinBytes(201 * ms, 120 * ms, 40 * ms, 100 * 48);
        check(join.readJoin(in, in.available(), drop) == 2 * ms);
        check(join.syncLatencyMs(50, in, 250) == 222); // both 2 ms spans consumed
        for (int i = 0; i < 12; i++) in.readFully(buf);
        check(join.joinBytes(77 * ms, 120 * ms, 40 * ms, 222 * 48) == 0);
        check(join.syncLatencyMs(50, in, 250) == 50); // regular queue again
    }

    public static void main(String[] args) throws Exception {
        syncLatency(16);
        syncLatency(32);
        slowStart(16);
        slowStart(32);
        for (int rate : new int[]{8000, 44100, 48000, 192000})
            for (int channels : new int[]{1, 2})
                for (int bits : new int[]{16, 32}) {
                    test(rate, channels, bits, false);
                    test(rate, channels, bits, true);
                }
        System.out.println("AudioCatchUpTest: ok");
    }
}
