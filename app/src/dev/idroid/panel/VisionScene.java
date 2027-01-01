// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Evidence for automatic visionOS recovery, independent of when the splash fades. */
final class VisionScene {
    // Custom programs may show frames without a launcher. This only dismisses
    // the splash, it never authorizes a restart.
    static boolean mayUncover(boolean launcher, long sinceFirstFrame) {
        return launcher || sinceFirstFrame >= 30_000;
    }

    // A separate, read-only panel client gets the current guest front buffer even
    // when Vulkan presents directly. Never count the Android splash, hint or cursor.
    static boolean visible(File home) {
        if (!new File(home, ".ikernel-shm/vision-launcher").isFile()) return false;
        try (HostSocket socket = HostSocket.connect(new File(home, "panel.sock"))) {
            socket.setSoTimeout(1500);
            return picture(socket.getInputStream());
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    // IDPW first, then optional power/sensor updates and one IDFB (kernel/hostlink.cpp).
    // Keep just one row. A partial, oversized or late picture cannot enable a reboot.
    static boolean picture(InputStream in) throws IOException {
        long start = System.nanoTime();
        ByteBuffer header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 32; i++) {
            if (!read(in, header.array(), start)) return false;
            int tag = header.getInt(0);
            if (tag == PanelLink.POWER) {
                if (header.getInt(4) != 1) return false;
                continue;
            }
            if (i == 0) return false;
            if (tag == PanelLink.SENSOR_RATE) continue;
            if (tag != PanelLink.FRAME) return false;
            int w = header.getInt(4), h = header.getInt(8);
            if (w < 4 || h < 4 || w > 8192 || h > 8192 || w * h > 8 * 1024 * 1024) return false;

            // Require distributed detail. A black frame (even with noisy alpha),
            // a flat clear colour or a small central logo is not a usable scene.
            byte[] row = new byte[4 * w];
            int[] low = new int[16], high = new int[16];
            java.util.Arrays.fill(low, 255);
            for (int y = 0; y < h; y++) {
                if (!read(in, row, start)) return false;
                if (y % 8 != 0) continue;
                for (int x = 0; x < w; x += 8) {
                    int cell = (4 * y / h) * 4 + 4 * x / w;
                    int at = 4 * x;
                    int level = ((row[at] & 255) + (row[at + 1] & 255) + (row[at + 2] & 255)) / 3;
                    low[cell] = Math.min(low[cell], level);
                    high[cell] = Math.max(high[cell], level);
                }
            }
            int detailed = 0;
            for (int k = 0; k < 16; k++) if (high[k] - low[k] >= 48) detailed++;
            return detailed > 4;
        }
        return false;
    }

    private static boolean read(InputStream in, byte[] buf, long start) throws IOException {
        for (int offset = 0; offset < buf.length;) {
            int n = in.read(buf, offset, buf.length - offset);
            if (n <= 0 || System.nanoTime() - start >= 1_500_000_000L) return false;
            offset += n;
        }
        return true;
    }
}
