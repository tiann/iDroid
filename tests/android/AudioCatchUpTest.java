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

        // fadeIn ramps up to 2 ms from silence and leaves subsequent frames untouched.
        int totalFrames = fade + 5;
        ByteBuffer full = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < totalFrames; i++) {
            for (int ch = 0; ch < channels; ch++) {
                int sign = ch == 0 ? 1 : -1;
                if (bits == 32) full.putFloat(i * frame + ch * (bits / 8), sign);
                else full.putShort(i * frame + ch * (bits / 8), (short) (sign * 32000));
            }
        }
        join.fadeIn(totalFrames * frame);
        for (int i = 0; i < totalFrames; i++) {
            double expectedScale = i < fade ? (i + 1.0) / (fade + 1) : 1.0;
            for (int ch = 0; ch < channels; ch++) {
                int off = i * frame + ch * (bits / 8);
                double value = bits == 32 ? full.getFloat(off) : full.getShort(off) / 32000.0;
                double expected = (ch == 0 ? 1.0 : -1.0) * expectedScale;
                check(Math.abs(value - expected) < .00005);
            }
        }
        // Short chunk (< 2 ms) fades over the chunk's own length without out-of-bounds writes.
        int shortFrames = Math.max(1, fade / 4);
        for (int i = 0; i < shortFrames + 1; i++) {
            for (int ch = 0; ch < channels; ch++) {
                int off = i * frame + ch * (bits / 8);
                if (bits == 32) full.putFloat(off, 1f);
                else full.putShort(off, (short) 32000);
            }
        }
        join.fadeIn(shortFrames * frame);
        for (int i = 0; i < shortFrames; i++) {
            double expectedScale = (i + 1.0) / (shortFrames + 1);
            int off = i * frame;
            double value = bits == 32 ? full.getFloat(off) : full.getShort(off) / 32000.0;
            check(Math.abs(value - expectedScale) < .00005);
        }
        int sentinelOff = shortFrames * frame;
        double sentinel = bits == 32 ? full.getFloat(sentinelOff) : full.getShort(sentinelOff) / 32000.0;
        check(Math.abs(sentinel - 1.0) < .00005);
    }

    public static void main(String[] args) throws Exception {
        for (int rate : new int[]{8000, 44100, 48000, 192000})
            for (int channels : new int[]{1, 2})
                for (int bits : new int[]{16, 32}) {
                    test(rate, channels, bits, false);
                    test(rate, channels, bits, true);
                }
        System.out.println("AudioCatchUpTest: ok");
    }
}
