// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Private app/root-helper pipe. MotionEvent parcels never cross an Android version or device. */
final class GestureBlockProtocol {
    static final int READY = 0x69444731, APPLIED = 1, MOTION = 2, UNCAPTURED = 3;
    static final int HEARTBEAT = -1, CLAIM = -2;
    static final int MAX_EVENT_BYTES = 65536;
    static final int LEASE_MS = 5000;

    /** Screen-coordinate window bounds and Android's reported system-gesture edge insets. */
    static final class Region {
        final int left, top, right, bottom, insetLeft, insetTop, insetRight, insetBottom;

        Region(int left, int top, int right, int bottom,
                int insetLeft, int insetTop, int insetRight, int insetBottom) {
            this.left = left; this.top = top; this.right = right; this.bottom = bottom;
            this.insetLeft = insetLeft; this.insetTop = insetTop;
            this.insetRight = insetRight; this.insetBottom = insetBottom;
        }

        boolean containsEdge(float x, float y) {
            long width = (long) right - left, height = (long) bottom - top;
            if (width <= 0 || height <= 0 || insetLeft < 0 || insetTop < 0
                    || insetRight < 0 || insetBottom < 0
                    || (long) insetLeft + insetRight >= width
                    || (long) insetTop + insetBottom >= height
                    || !(x >= left && x < right && y >= top && y < bottom)) return false;
            return x - left < insetLeft || right - x <= insetRight
                    || y - top < insetTop || bottom - y <= insetBottom;
        }
    }

    static final class Claim {
        final int session, deviceId;
        final long downTime;
        final Region region;

        Claim(int session, int deviceId, long downTime, Region region) {
            this.session = session; this.deviceId = deviceId;
            this.downTime = downTime; this.region = region;
        }
    }

    /** Reads the payload after the CLAIM command has already been consumed. */
    static Claim readClaim(DataInputStream in) throws IOException {
        int session = in.readInt(), deviceId = in.readInt();
        long downTime = in.readLong();
        if (session <= 0 || downTime < 0) throw new IOException("Invalid gesture claim");
        return new Claim(session, deviceId, downTime, new Region(
                in.readInt(), in.readInt(), in.readInt(), in.readInt(),
                in.readInt(), in.readInt(), in.readInt(), in.readInt()));
    }

    static void writeClaim(DataOutputStream out, Claim claim) throws IOException {
        out.writeInt(CLAIM);
        out.writeInt(claim.session); out.writeInt(claim.deviceId); out.writeLong(claim.downTime);
        Region r = claim.region;
        out.writeInt(r.left); out.writeInt(r.top); out.writeInt(r.right); out.writeInt(r.bottom);
        out.writeInt(r.insetLeft); out.writeInt(r.insetTop);
        out.writeInt(r.insetRight); out.writeInt(r.insetBottom);
    }

    static boolean capturesSource(int source) {
        // Android InputDevice.SOURCE_TOUCHSCREEN and SOURCE_STYLUS (public API constants).
        return (source & 0x1002) == 0x1002 || (source & 0x4002) == 0x4002;
    }

    static byte[] readEvent(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length <= 0 || length > MAX_EVENT_BYTES) throw new IOException("Invalid captured event length");
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }

    static void writeEvent(DataOutputStream out, int session, byte[] bytes) throws IOException {
        if (bytes.length <= 0 || bytes.length > MAX_EVENT_BYTES) throw new IOException("Captured event too large");
        out.writeInt(MOTION);
        out.writeInt(session);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private GestureBlockProtocol() { }
}
