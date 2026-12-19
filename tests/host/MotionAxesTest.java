// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Host JVM checks for motion sampling and display-frame conversion. */
public final class MotionAxesTest {
    private static final float G = 9.80665f;
    private static final float S2 = (float) Math.sqrt(0.5);
    private static int failures;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            System.err.println("FAIL: " + msg);
            failures++;
        } else {
            System.out.println("ok " + msg);
        }
    }

    private static boolean near(float a, float b) {
        return Math.abs(a - b) < 1e-5f;
    }

    private static void testVectorRemap() {
        check(near(MotionAxes.remapX(MotionAxes.ROTATION_0, 2, 3), 2) &&
              near(MotionAxes.remapY(MotionAxes.ROTATION_0, 2, 3), 3),
              "ROTATION_0 is identity");
        check(near(MotionAxes.remapX(MotionAxes.ROTATION_90, 2, 3), -3) &&
              near(MotionAxes.remapY(MotionAxes.ROTATION_90, 2, 3), 2),
              "ROTATION_90 maps natural (+x, +y) to screen (+y, -x)");
        check(near(MotionAxes.remapX(MotionAxes.ROTATION_180, 2, 3), -2) &&
              near(MotionAxes.remapY(MotionAxes.ROTATION_180, 2, 3), -3),
              "ROTATION_180 negates both screen axes");
        check(near(MotionAxes.remapX(MotionAxes.ROTATION_270, 2, 3), 3) &&
              near(MotionAxes.remapY(MotionAxes.ROTATION_270, 2, 3), -2),
              "ROTATION_270 maps natural (+x, +y) to screen (-y, +x)");
    }

    private static void testFlatFromGravity() {
        check(MotionAxes.flatFromGravity(new float[]{0, 0, G}, G, 0) == 5 &&
              MotionAxes.flatFromGravity(new float[]{0, 0, -G}, G, 5) == 6,
              "face up and face down follow the sign of Z");
        for (int sign : new int[]{-1, 1}) {
            check(MotionAxes.flatFromGravity(new float[]{sign * G, 0, 0}, G, 5) == 0 &&
                  MotionAxes.flatFromGravity(new float[]{0, sign * G, 0}, G, 6) == 0,
                  "upright in either display frame leaves the turn to Android");
        }
        for (int held : new int[]{0, 5, 6}) {
            check(MotionAxes.flatFromGravity(new float[]{0.47f * G, 0, 0.88f * G}, G, held) == held &&
                  MotionAxes.flatFromGravity(new float[]{0, 0, 0.7f * G}, G, held) == held &&
                  MotionAxes.flatFromGravity(new float[]{1.3f * G, 0, 0}, G, held) == held &&
                  MotionAxes.flatFromGravity(new float[]{Float.NaN, 0, G}, G, held) == held,
                  "hysteresis and motion preserve state " + held);
        }
    }

    private static long[] runGate(int us, long... millis) {
        MotionAxes.RateGate gate = new MotionAxes.RateGate();
        long count = 0, maxGap = 0, last = -1;
        for (long ms : millis) {
            long ns = ms * 1_000_000L;
            if (gate.accept(ns, us)) {
                if (last >= 0) maxGap = Math.max(maxGap, ns - last);
                last = ns;
                count++;
            }
        }
        return new long[]{count, maxGap};
    }

    private static long[] alternatingMillis(int count, long a, long b) {
        long[] out = new long[count];
        for (int i = 1; i < count; i++) out[i] = out[i - 1] + ((i & 1) == 1 ? a : b);
        return out;
    }

    private static void testIdleSampling() {
        check(MotionAxes.useRaw(200_000, 20_000, 200_000) &&
              !MotionAxes.useRaw(500_000, 20_000, 500_000) &&
              !MotionAxes.useRaw(200_000, 0, 200_000) &&
              !MotionAxes.useRaw(200_000, 200_000, 200_000) &&
              !MotionAxes.useRaw(200_000, 20_000, 40_000),
              "only substitute when the accelerometer can meet the slow request");
        check(MotionAxes.batchLatencyUs(200_000, 20_000, 16) == 100_000 &&
              MotionAxes.batchLatencyUs(200_000, 20_000, 0) == 0 &&
              MotionAxes.batchLatencyUs(200_000, 200_000, 16) == 0 &&
              MotionAxes.batchLatencyUs(200_000, 0, 16) == 0,
              "only batch an oversampling auxiliary sensor with a FIFO");
        for (int us : new int[]{10_000, 20_000, 50_000, 100_000, 199_999}) {
            MotionAxes.RateGate gate = new MotionAxes.RateGate();
            check(!MotionAxes.useRaw(us, 5_000, 200_000) &&
                  MotionAxes.batchLatencyUs(us, 5_000, 16) == 0 &&
                  gate.accept(0, us) && gate.accept(5_000_000, us),
                  "native, immediate samples at " + us + " us");
        }
        MotionAxes.RateGate gate = new MotionAxes.RateGate();
        int count = 0;
        for (int i = 0; i < 50; i++) {
            if (gate.accept(i * 20_000_000L, 200_000)) count++;
        }
        check(count == 5, "50 Hz input delivers five samples per second at idle");
        check(gate.accept(10, 200_000) && gate.accept(190_000_010, 200_000),
              "clock reset and on-rate jitter do not cost a sample");
        check(!gate.accept(191_000_000, 200_000) && !gate.accept(192_000_000, 0) &&
              new MotionAxes.RateGate().accept(193_000_000, 200_000),
              "a fresh registration does not inherit the previous deadline");
        gate = new MotionAxes.RateGate();
        check(gate.accept(0, 200_000) && gate.accept(130_000_000, 200_000),
              "do not turn a 130 ms cadence into a stale 260 ms gap");
        gate = new MotionAxes.RateGate();
        check(gate.accept(0, 500_000) && !gate.accept(250_000_000, 500_000) &&
              gate.accept(500_000_000, 500_000), "honor intervals longer than the FastPath window");

        long[] jitter120 = runGate(200_000, 0, 120, 260);
        check(jitter120[0] == 3 && jitter120[1] == 140_000_000L,
              "0, 120, 260 ms jitter keeps FastPath gaps under 250 ms");
        long[] repeat120 = runGate(200_000, alternatingMillis(9, 120, 140));
        long[] repeat110 = runGate(200_000, alternatingMillis(9, 110, 140));
        long[] longShort = runGate(200_000, 0, 145, 240, 395, 490, 645);
        long[] threeStep = runGate(200_000, 0, 75, 150, 250, 325, 400, 500);
        check(repeat120[1] < 250_000_000L && repeat110[1] < 250_000_000L &&
              longShort[1] < 250_000_000L && threeStep[1] < 250_000_000L,
              "sustained and alternating jitter never exceed the 250 ms FastPath window");

        long[] steady10Hz = runGate(200_000, 0, 100, 200, 300, 400, 500, 600, 700, 800, 900);
        long[] steady15Hz = runGate(200_000, 0, 67, 133, 200, 267, 333, 400, 467, 533, 600,
                                    667, 733, 800, 867, 933);
        long[] jitter50Hz = runGate(200_000, alternatingMillis(50, 15, 25));
        long[] jitter20Hz = runGate(200_000, alternatingMillis(20, 40, 60));
        long[] burstAfterSlow = runGate(200_000, 0, 210, 211, 420);
        check(steady10Hz[0] == 5 && steady10Hz[1] == 200_000_000L &&
              steady15Hz[0] == 5 && steady15Hz[1] == 200_000_000L &&
              jitter50Hz[0] == 5 && jitter50Hz[1] < 250_000_000L &&
              jitter20Hz[0] == 5 && jitter20Hz[1] < 250_000_000L &&
              burstAfterSlow[0] == 3 && burstAfterSlow[1] == 210_000_000L,
              "in-budget cadences stay at idle rate without extra wakeups");
    }

    private static void testUserAcceleration() {
        float[] out = new float[3], flat = {1, 0, 0, 0}, pitch = {S2, S2, 0, 0};
        check(MotionAxes.userAcceleration(flat, flat, 1, new float[]{0, 0, 2 * G}, G, out) &&
              near(out[0], 0) && near(out[1], 0) && near(out[2], -1),
              "upward acceleration has the iOS sign and units");
        check(MotionAxes.userAcceleration(pitch, pitch, 1, new float[]{G / 2, G, 0}, G, out) &&
              near(out[0], -0.5f) && near(out[1], 0) && near(out[2], 0) &&
              near(MotionAxes.remapY(MotionAxes.ROTATION_270, out[0], out[1]), 0.5f),
              "subtract portrait gravity before remapping lateral acceleration");
        float[] roll = {2, 0, 2, 0};
        check(MotionAxes.userAcceleration(roll, roll, 1, new float[]{-G, 0, 0}, G, out) &&
              near(out[0], 0) && near(out[1], 0) && near(out[2], 0),
              "non-unit quaternion still removes one g");
        MotionAxes.RawAcceleration raw = new MotionAxes.RawAcceleration();
        float[] tilted = {0, G * S2, G * S2};
        check(raw.sample(0, flat, G) == null, "no acceleration before the first reading");
        raw.record(100_000_000, tilted);
        out = raw.sample(200_000_000, new float[]{-S2, -S2, 0, 0}, G);
        check(out != null && near(out[0], 0) && near(out[1], 0) && near(out[2], 0),
              "halfway through a pitch, a quaternion sign flip does not leak gravity");
        check(raw.sample(400_000_000, pitch, G) == null,
              "do not reuse a stale reading across intervals");
        raw.record(600_000_000, tilted);
        check(raw.sample(700_000_000, pitch, G) == null,
              "do not interpolate across an interrupted attitude span");
        raw.record(910_000_000, tilted);
        check(raw.sample(900_000_000, pitch, G) == null,
              "do not extrapolate future readings");
        raw.record(900_000_000, tilted);
        check(raw.sample(900_000_000, new float[4], G) == null,
              "invalid attitude cannot replay the previous acceleration");
        raw = new MotionAxes.RawAcceleration();
        raw.record(90, tilted);
        boolean firstNull = raw.sample(100, flat, G) == null;
        raw.record(101, new float[]{0, 0, G});
        check(firstNull && raw.sample(101, flat, G) != null,
              "a reconnect needs matching timestamps or two fresh attitudes");

        // Interleaved callbacks: raw accel repeatedly arrives ahead of attitude timestamps.
        raw = new MotionAxes.RawAcceleration();
        raw.record(100_000_000, new float[]{G / 2, G * S2, G * S2});
        boolean leadingNull = raw.sample(0, flat, G) == null;
        raw.record(300_000_000, new float[]{-G / 4, G, 0});
        float[] s1 = raw.sample(200_000_000, new float[]{-S2, -S2, 0, 0}, G);
        boolean ok1 = s1 != null && near(s1[0], -0.5f) && near(s1[1], 0) && near(s1[2], 0);
        raw.record(500_000_000, new float[]{G / 4, G * S2, G * S2});
        float[] s2 = raw.sample(400_000_000, pitch, G);
        boolean ok2 = s2 != null && near(s2[0], 0.25f) && near(s2[1], 0) && near(s2[2], 0);
        raw.record(700_000_000, new float[]{0, 0, G});
        float[] s3 = raw.sample(600_000_000, flat, G);
        boolean ok3 = s3 != null && near(s3[0], -0.25f) && near(s3[1], 0) && near(s3[2], 0);
        check(leadingNull && ok1 && ok2 && ok3,
              "interleaved accel ahead of attitude interpolates the prior raw reading");

        // Ring history also covers exact matches and duplicate future timestamps, while newer usable wins.
        raw = new MotionAxes.RawAcceleration();
        raw.record(0, new float[]{G / 2, 0, G});
        raw.record(200_000_000, new float[]{0, 0, G});
        raw.record(200_000_000, new float[]{0, 0, G});
        out = raw.sample(0, flat, G);
        boolean exactPrior = out != null && near(out[0], -0.5f) && near(out[1], 0) && near(out[2], 0);
        raw = new MotionAxes.RawAcceleration();
        raw.sample(0, flat, G);
        raw.record(50_000_000, new float[]{G, 0, G});
        raw.record(150_000_000, new float[]{G / 4, 0, G});
        out = raw.sample(200_000_000, flat, G);
        boolean prefersNewer = out != null && near(out[0], -0.25f) && near(out[1], 0) && near(out[2], 0);
        check(exactPrior && prefersNewer,
              "ring history keeps exact prior matches and picks the newer usable sample");

        // Multi-callback accel lead: 190, 210, 230 ms arrive before attitude at 200 ms.
        raw = new MotionAxes.RawAcceleration();
        float[] accel190 = {G / 2, G, 0};
        float[] expected = new float[3];
        MotionAxes.userAcceleration(flat, pitch, 190f / 200f, accel190, G, expected);
        boolean startNull = raw.sample(0, flat, G) == null;
        raw.record(190_000_000, accel190);
        raw.record(210_000_000, new float[]{0, G, 0});
        raw.record(230_000_000, new float[]{-G, G, 0});
        out = raw.sample(200_000_000, pitch, G);
        check(startNull && out != null && near(out[0], -0.5f) &&
              near(out[0], expected[0]) && near(out[1], expected[1]) && near(out[2], expected[2]),
              "multi-callback accel lead picks 190 ms reading for 200 ms attitude");

        // Repeated cycles of 50 Hz accel with delayed 5 Hz attitude delivery and duplicate timestamps.
        raw = new MotionAxes.RawAcceleration();
        boolean cyclesOk = raw.sample(0, flat, G) == null;
        float[] prevQ = flat;
        long nextAccelMs = 10;
        for (int cycle = 1; cycle <= 4; cycle++) {
            long attitudeMs = cycle * 200L;
            long targetMs = attitudeMs - 10;
            while (nextAccelMs <= attitudeMs + 50) {
                raw.record(nextAccelMs * 1_000_000L, new float[]{(nextAccelMs / 1000f) * G, 0, G});
                nextAccelMs += 20;
            }
            // Duplicate newest timestamp and negative timestamp must not evict usable readings.
            raw.record((nextAccelMs - 20) * 1_000_000L, new float[]{0, 0, G});
            raw.record(-1, new float[]{9 * G, 0, G});
            float[] curQ = (cycle & 1) == 1 ? pitch : flat;
            MotionAxes.userAcceleration(prevQ, curQ, 190f / 200f,
                    new float[]{(targetMs / 1000f) * G, 0, G}, G, expected);
            out = raw.sample(attitudeMs * 1_000_000L, curQ, G);
            cyclesOk &= out != null && near(out[0], -targetMs / 1000f) &&
                    near(out[0], expected[0]) && near(out[1], expected[1]) && near(out[2], expected[2]);
            prevQ = curQ;
        }
        check(cyclesOk, "oversampled accel with delayed attitude delivery stays interpolated across cycles");
    }

    private static void testFoldingDisplay() {
        // Same natural sample before, during and after switching to a landscape panel.
        float[] q = {S2, 0, 0, -S2}, out = new float[4];
        for (int width : new int[]{1080, 2400, 1080}) {
            int rot = MotionAxes.portraitRotation(width, 1800);
            MotionAxes.remapQuaternion(rot, q, out);
            float x = MotionAxes.remapX(rot, -G, 0), y = MotionAxes.remapY(rot, -G, 0);
            boolean inner = width == 2400;
            check(near(x, inner ? 0 : -G) && near(y, inner ? G : 0) &&
                  near(out[2], inner ? 0 : -S2) && near(out[3], inner ? 1 : S2),
                  "portrait vectors and attitude for physical width " + width);
        }
    }

    private static void testQuaternionRemap() {
        float[] out = new float[10];
        // Device rotated +90° CCW in world space -> q_dev = (cos 45°, 0, 0, +sin 45°).
        // At ROTATION_90 the screen aligns with world, so screen attitude must be identity (0, 0, 0, 1).
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_90, new float[]{S2, 0, 0, S2}, out);
        check(near(out[0], 0) && near(out[1], 0) && near(out[2], 0) && near(Math.abs(out[3]), 1),
              "ROTATION_90 cancels +90° Z natural attitude to identity");

        // Device rotated -90° CW in world space -> q_dev = (cos 45°, 0, 0, -sin 45°).
        // At ROTATION_270 the screen aligns with world -> identity.
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_270, new float[]{S2, 0, 0, -S2}, out);
        check(near(out[0], 0) && near(out[1], 0) && near(out[2], 0) && near(Math.abs(out[3]), 1),
              "ROTATION_270 cancels -90° Z natural attitude to identity");

        // Device rotated 180° in world space -> q_dev = (0, 0, 0, 1).
        // At ROTATION_180 the screen aligns with world -> identity (sign +/-1).
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_180, new float[]{0, 0, 0, 1}, out);
        check(near(out[0], 0) && near(out[1], 0) && near(out[2], 0) && near(Math.abs(out[3]), 1),
              "ROTATION_180 cancels 180° Z natural attitude to identity");

        // Mixed-axis attitude verification: pitch +90° around natural X -> q_dev = (c, c, 0, 0),
        // which maps natural (+X, +Y, +Z) -> world (+X, +Z, -Y).
        // For every display rotation, rotating screen basis vectors e_x, e_y, e_z by q_screen
        // must match rotating their natural counterparts by q_dev:
        //   ROTATION_90:  screen +X = nat -Y -> -Z_w; screen +Y = nat +X -> +X_w; screen +Z = nat +Z -> -Y_w
        //   ROTATION_180: screen +X = nat -X -> -X_w; screen +Y = nat -Y -> -Z_w; screen +Z = nat +Z -> -Y_w
        //   ROTATION_270: screen +X = nat +Y -> +Z_w; screen +Y = nat -X -> -X_w; screen +Z = nat +Z -> -Y_w
        float[] pitchX90 = {S2, S2, 0, 0};
        checkScreenBasis(MotionAxes.ROTATION_0,   pitchX90,  1,  0,  0,   0,  0,  1,   0, -1,  0);
        checkScreenBasis(MotionAxes.ROTATION_90,  pitchX90,  0,  0, -1,   1,  0,  0,   0, -1,  0);
        checkScreenBasis(MotionAxes.ROTATION_180, pitchX90, -1,  0,  0,   0,  0, -1,   0, -1,  0);
        checkScreenBasis(MotionAxes.ROTATION_270, pitchX90,  0,  0,  1,  -1,  0,  0,   0, -1,  0);

        // Arbitrary unit quaternion preserves unit norm across every rotation.
        float[] q = {0.5f, 0.5f, 0.5f, 0.5f};
        for (int rot = 0; rot <= 3; ++rot) {
            MotionAxes.remapQuaternion(rot, q, out);
            float norm2 = out[0] * out[0] + out[1] * out[1] + out[2] * out[2] + out[3] * out[3];
            check(near(norm2, 1f), "rotation " + rot + " preserves quaternion unit norm");
        }
    }

    private static void checkScreenBasis(
            int rot, float[] qDev,
            float ex0, float ex1, float ex2,
            float ey0, float ey1, float ey2,
            float ez0, float ez1, float ez2) {
        float[] out = new float[10];
        MotionAxes.remapQuaternion(rot, qDev, out);
        float x = out[0], y = out[1], z = out[2], w = out[3];
        // Columns of rotation matrix R(q) = images of screen basis e_x, e_y, e_z in world space.
        float rx0 = 1 - 2 * (y * y + z * z), rx1 = 2 * (x * y + w * z), rx2 = 2 * (x * z - w * y);
        float ry0 = 2 * (x * y - w * z),     ry1 = 1 - 2 * (x * x + z * z), ry2 = 2 * (y * z + w * x);
        float rz0 = 2 * (x * z + w * y),     rz1 = 2 * (y * z - w * x),     rz2 = 1 - 2 * (x * x + y * y);
        check(near(rx0, ex0) && near(rx1, ex1) && near(rx2, ex2) &&
              near(ry0, ey0) && near(ry1, ey1) && near(ry2, ey2) &&
              near(rz0, ez0) && near(rz1, ez1) && near(rz2, ez2),
              "mixed-axis pitchX90 rotation " + rot + " maps screen basis to expected world axes");
    }

    public static void main(String[] args) {
        testVectorRemap();
        testFlatFromGravity();
        testIdleSampling();
        testUserAcceleration();
        testFoldingDisplay();
        testQuaternionRemap();
        if (failures > 0) {
            System.err.println(failures + " failed");
            System.exit(1);
        }
        System.out.println("all passed");
    }
}
