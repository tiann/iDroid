// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.IOException;

/** Guest camera control stream, shared with the one-byte shutter command. */
final class CameraMetering {
    static final int TRIGGER = 0, AF = 1, AE = 2, BIAS = 3;
    static final int CLEAR_AF = 4, CLEAR_AE = 5, CLEAR_BIAS = 6, PREVIEW = 7;
    final int kind, x, y;

    private CameraMetering(int kind, int x, int y) {
        this.kind = kind;
        this.x = x;
        this.y = y;
    }

    static CameraMetering read(int command, DataInputStream in) throws IOException {
        if (command == 3) return new CameraMetering(BIAS, in.readByte(), 0);
        if (command != 2) throw new IOException("Unknown camera control");
        int kind = in.readUnsignedByte();
        if (kind == PREVIEW) return new CameraMetering(kind, in.readUnsignedShort(), in.readUnsignedShort());
        if (kind == TRIGGER || (kind >= CLEAR_AF && kind <= CLEAR_BIAS)) return new CameraMetering(kind, 0, 0);
        if (kind != AF && kind != AE) throw new IOException("Unknown metering region");
        return new CameraMetering(kind, in.readUnsignedByte(), in.readUnsignedByte());
    }

    int compensation(float step, int min, int max) {
        return Math.max(min, Math.min(max, Math.round(x / (16f * step))));
    }

    static final class State {
        CameraMetering af, ae, bias;
        int width, height;
        boolean pending;

        boolean takeTrigger() {
            boolean trigger = pending;
            pending = false;
            return trigger;
        }

        void update(CameraMetering value) {
            switch (value.kind) {
                case AF: af = value; pending = true; break;
                case TRIGGER: pending = true; break;
                case AE: ae = value; break;
                case BIAS: bias = value; break;
                case CLEAR_AF: af = null; pending = false; break;
                case CLEAR_AE: ae = null; break;
                case CLEAR_BIAS: bias = null; break;
                case PREVIEW: width = value.x; height = value.y; break;
            }
        }
    }

    // Undo fill_nv12's centered, chroma-aligned crop along one delivered axis.
    private static double uncrop(int point, int size, int other, int dst, int across) {
        if (dst <= 0 || across <= 0 || (long) size * across <= (long) other * dst)
            return point / 255.0;
        int span = (int) ((long) other * dst / across) & ~1;
        int start = ((size - span) / 2) & ~1;
        return (start + point * span / 255.0) / size;
    }

    // Reverse the provider crop, rotation and Camera2 aspect crop in that order.
    int[] sensor(State state, int degrees, int frameWidth, int frameHeight, int width, int height) {
        double u = uncrop(x, frameWidth, frameHeight, state.width, state.height);
        double v = uncrop(y, frameHeight, frameWidth, state.height, state.width);
        double sx = degrees == 90 ? v : degrees == 180 ? 1 - u : degrees == 270 ? 1 - v : u;
        double sy = degrees == 90 ? 1 - u : degrees == 180 ? 1 - v : degrees == 270 ? u : v;
        double aspect = degrees == 90 || degrees == 270
                ? (double) frameHeight / frameWidth : (double) frameWidth / frameHeight;
        double w = Math.min(width, height * aspect), h = Math.min(height, width / aspect);
        return new int[]{(int) Math.round(width / 2.0 + (sx - 0.5) * w),
                         (int) Math.round(height / 2.0 + (sy - 0.5) * h)};
    }
}
