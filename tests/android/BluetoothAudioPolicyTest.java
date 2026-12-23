// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public final class BluetoothAudioPolicyTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        // 48 kHz stereo 16-bit for 320 ms = 61,440 bytes.
        int b48 = BluetoothAudioPolicy.bufferBytes(48000, 4096);
        check(b48 == 61440, "expected 61440, got " + b48);
        check(b48 % BluetoothAudioPolicy.FRAME_BYTES == 0, "48k aligned");

        // 44.1 kHz stereo 16-bit for 320 ms = 56,448 bytes.
        int b44 = BluetoothAudioPolicy.bufferBytes(44100, 1000);
        check(b44 == 56448, "expected 56448, got " + b44);
        check(b44 % BluetoothAudioPolicy.FRAME_BYTES == 0, "44.1k aligned");

        // When Android reports a larger unaligned minBufferSize, round up to frame boundary.
        int large = BluetoothAudioPolicy.bufferBytes(48000, 70001);
        check(large == 70004, "expected 70004, got " + large);

        // Start threshold stays compact relative to 320 ms buffer, and clamps on tiny buffers.
        int t48 = BluetoothAudioPolicy.startThresholdFrames(48000, 48000 * 320 / 1000);
        check(t48 == 1440, "48k start threshold expected 1440, got " + t48);
        int t44 = BluetoothAudioPolicy.startThresholdFrames(44100, 44100 * 320 / 1000);
        check(t44 == 1323, "44.1k start threshold expected 1323, got " + t44);
        check(BluetoothAudioPolicy.startThresholdFrames(48000, 500) == 250, "tiny buffer clamped to half");
        check(BluetoothAudioPolicy.startThresholdFrames(48000, 1) == 1, "minimum 1 frame");

        // Only live verified A2DP with background audio enabled survives focus loss.
        check(BluetoothAudioPolicy.shouldKeepOnFocusLoss(true, true, true), "keep live A2DP when enabled");
        check(!BluetoothAudioPolicy.shouldKeepOnFocusLoss(false, true, true), "do not keep CarPlay");
        check(!BluetoothAudioPolicy.shouldKeepOnFocusLoss(true, false, true), "do not keep stopped A2DP");
        check(!BluetoothAudioPolicy.shouldKeepOnFocusLoss(true, true, false), "do not keep when disabled");

        // Failed focus requests retry on cadence, never while a claim exists or after permanent loss.
        check(BluetoothAudioPolicy.shouldRetryFocus(false, false, 2000L, 2000L), "retry at deadline");
        check(BluetoothAudioPolicy.shouldRetryFocus(false, false, 2500L, 2000L), "retry after deadline");
        check(!BluetoothAudioPolicy.shouldRetryFocus(false, false, 1999L, 2000L), "wait before deadline");
        check(!BluetoothAudioPolicy.shouldRetryFocus(false, false, 2000L, 0L), "no retry without deadline");
        check(!BluetoothAudioPolicy.shouldRetryFocus(true, false, 5000L, 2000L), "no retry with active claim");
        check(!BluetoothAudioPolicy.shouldRetryFocus(false, true, 5000L, 2000L), "no retry after permanent loss");

        System.out.println("BluetoothAudioPolicyTest: ok");
    }
}
