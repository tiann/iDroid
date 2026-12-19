// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;

public final class CameraMeteringTest {
    private static void check(int[] point, int x, int y) {
        if (point[0] != x || point[1] != y)
            throw new AssertionError(point[0] + "," + point[1] + " expected " + x + "," + y);
    }

    public static void main(String[] args) throws Exception {
        byte[] commands = {2, 1, 10, (byte)200, 3, 32, 3, -32, 2, 0, 1, 2, 2, 42};
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(commands));
        CameraMetering af = CameraMetering.read(in.read(), in);
        CameraMetering.State state = new CameraMetering.State();
        state.update(af);
        check(af.sensor(state, 90, 255, 255, 255, 255), 200, 245);
        check(af.sensor(state, 270, 255, 255, 255, 255), 55, 10);
        // Camera2 crops 3000 sensor rows to 2250 for a 16:9 stream.
        check(af.sensor(state, 0, 1920, 1080, 4000, 3000), 157, 2140);
        byte[] updates = {2, 7, 5, 0, 3, (byte)192, 2, 2, 42, 32, 3, 16, 2, 5, 2, 6, 2, 0, 2, 4};
        DataInputStream controls = new DataInputStream(new ByteArrayInputStream(updates));
        for (int i = 0; i < 3; i++) state.update(CameraMetering.read(controls.read(), controls));
        // PrimaryScaler's 1280x960 pool then crops 1920 columns to 1440.
        check(af.sensor(state, 0, 1920, 1080, 4000, 3000), 618, 2140);
        check(af.sensor(state, 90, 1920, 1080, 3000, 4000), 2140, 3382);
        if (state.ae == null || state.bias == null || !state.takeTrigger() || state.takeTrigger())
            throw new AssertionError("startup AF should fire once");
        for (int i = 0; i < 3; i++) state.update(CameraMetering.read(controls.read(), controls));
        if (state.ae != null || state.bias != null || state.af != af || !state.pending)
            throw new AssertionError("independent AE and EV reset");
        state.update(CameraMetering.read(controls.read(), controls));
        if (state.af != null || state.pending) throw new AssertionError("AF reset");
        if (CameraMetering.read(in.read(), in).compensation(1f / 3, -9, 9) != 6) throw new AssertionError();
        if (CameraMetering.read(in.read(), in).compensation(0.5f, -3, 3) != -3) throw new AssertionError();
        if (CameraMetering.read(in.read(), in).kind != CameraMetering.TRIGGER || in.read() != 1)
            throw new AssertionError();
        try {
            CameraMetering.read(in.read(), in);
            throw new AssertionError("accepted truncated region");
        } catch (EOFException expected) {}
    }
}
