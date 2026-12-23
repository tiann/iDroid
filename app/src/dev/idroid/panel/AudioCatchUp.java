// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Join the two sides of a PCM backlog drop without a hard step in the waveform. */
final class AudioCatchUp {
    private final int sample, frame, rate;
    private long startupBytes, nextJoinFrame;
    private boolean firstRead;
    private final ByteBuffer start, end;

    AudioCatchUp(int rate, int channels, int bits, byte[] buffer) {
        this.rate = rate;
        sample = bits / 8;
        frame = channels * sample;
        // Two milliseconds of the old stream, allocated once per connection.
        start = ByteBuffer.allocate(rate / 500 * frame).order(ByteOrder.LITTLE_ENDIAN);
        end = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);
    }

    // AudioTrack.play() can block for hundreds of milliseconds while the guest
    // continues sending PCM. Dropping straight to the normal target on return
    // cuts out the first syllable after the initial read. Allow only the measured
    // start delay, bounded even if the audio service hangs.
    void onStart(long delayMs, long writtenFrames) {
        startupBytes = Math.min(400, Math.max(0, delayMs)) * rate / 1000 * frame;
        firstRead = true;
        nextJoinFrame = writtenFrames + rate / 25;
    }

    /** Haptics follow newly generated audio, behind any PCM retained during recovery. */
    int syncLatencyMs(int trackMs, DataInputStream in, int capMs) throws IOException {
        // Sample after the write so neither a normal read nor either side of a join
        // counts twice. Keep this delay out of the HAL estimate.
        long pendingMs = startupBytes == 0 ? 0 : in.available() / frame * 1000L / rate;
        return (int) Math.min(capMs, trackMs + pendingMs);
    }

    /** Bytes to join at this read. The regular lag limit still handles unrelated stalls. */
    long joinBytes(long lag, int limit, int keep, long writtenFrames) {
        if (lag <= (firstRead ? limit : limit * 2L / 3) || lag > limit + startupBytes)
            startupBytes = 0;
        firstRead = false;
        if (startupBytes == 0) return lag > limit ? lag - keep : 0;
        // Let ordinary gaps drain the backlog. In continuous audio overlap two
        // adjacent 2 ms spans at most once per 40 ms of output. Both spans are
        // heard, with no intervening samples thrown away. Leave some headroom
        // for the next guest packet before returning to the normal limit.
        if (writtenFrames < nextJoinFrame) return 0;
        nextJoinFrame = writtenFrames + rate / 25;
        return start.capacity();
    }

    /** Called at a frame boundary. Read only already queued frames, returning bytes to play. */
    int readJoin(DataInputStream in, int available, long excess) throws IOException {
        int frames = available / frame;
        // Leave room for the incoming side even when the track alone exceeds the
        // keep target. Never wait for the next guest IO cycle to finish a join.
        int overlap = Math.min(start.capacity() / frame, frames / 2);
        int skip = (int) Math.min(excess / frame, frames - overlap);
        overlap = Math.min(overlap, skip);
        int bytes = overlap * frame;
        in.readFully(start.array(), 0, bytes);
        for (int left = skip * frame - bytes; left > 0;) {
            int drop = Math.min(left, end.capacity());
            in.readFully(end.array(), 0, drop);
            left -= drop;
        }
        in.readFully(end.array(), 0, bytes);
        return bytes;
    }

    /** If the playback head caught up while we read, the preceding samples are silence. */
    void blend(int bytes, boolean fromSilence) {
        int overlap = bytes / frame;
        for (int i = 0; i < overlap; i++) {
            float weight = (i + 1f) / (overlap + 1);
            for (int offset = i * frame; offset < (i + 1) * frame; offset += sample) {
                if (sample == 4) {
                    float a = fromSilence ? 0 : start.getFloat(offset), b = end.getFloat(offset);
                    end.putFloat(offset, a * (1 - weight) + b * weight);
                } else {
                    int a = fromSilence ? 0 : start.getShort(offset), b = end.getShort(offset);
                    end.putShort(offset, (short) Math.round(a + (b - a) * weight));
                }
            }
        }
    }
}
