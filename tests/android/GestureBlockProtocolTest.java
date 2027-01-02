// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;

public final class GestureBlockProtocolTest {
    private static void rejects(int length, byte[] payload) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(length);
        out.write(payload);
        try {
            GestureBlockProtocol.readEvent(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
            throw new AssertionError("accepted invalid/truncated event of length " + length);
        } catch (IOException expected) { }
    }

    public static void main(String[] args) throws IOException {
        if (!GestureBlockProtocol.capturesSource(0x1002) || !GestureBlockProtocol.capturesSource(0x4002)
                || !GestureBlockProtocol.capturesSource(0x5002) || GestureBlockProtocol.capturesSource(0x2002)
                || GestureBlockProtocol.capturesSource(0x100008) || GestureBlockProtocol.capturesSource(0x101))
            throw new AssertionError("touch/stylus capture must preserve mouse, joystick and keyboard input");
        byte[] payload = new byte[512];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) i;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        GestureBlockProtocol.writeEvent(new DataOutputStream(bytes), 7, payload);
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        if (in.readInt() != GestureBlockProtocol.MOTION || in.readInt() != 7
                || !Arrays.equals(payload, GestureBlockProtocol.readEvent(in)) || in.available() != 0)
            throw new AssertionError("event framing lost data or session");
        rejects(-1, payload);
        rejects(0, payload);
        rejects(GestureBlockProtocol.MAX_EVENT_BYTES + 1, payload);
        rejects(payload.length + 1, payload);
    }
}
