// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * RichTap, which several makers build into their Android (android.os.HapticPlayer): events
 * with an intensity and a frequency of their own, as iOS's have, in RichTap's HE format. Calls
 * the vendor framework by name. Android's effects take over if a required method fails.
 */
final class RichTapHaptics extends Haptics {
    private static final int LONGEST_MS = 5000;  // RichTap takes no longer event
    private static final float RESTART = 0.2f;

    private final Method create, start, stop;
    private final Method update;  // the strength of an event that plays; null where there is none (Xiaomi)
    private final Constructor<?> player;
    private Object playing;  // the vibration's player
    private long until;      // when it ends by itself
    private float strengthNow;
    private boolean failed;

    /** Null where the device has no RichTap. */
    static RichTapHaptics create(Context c) {
        try {
            return new RichTapHaptics(c);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    private RichTapHaptics(Context c) throws ReflectiveOperationException {
        super(c);
        Class<?> effect = Class.forName("android.os.DynamicEffect");
        Class<?> p = Class.forName("android.os.HapticPlayer");
        if (!Boolean.TRUE.equals(p.getMethod("isAvailable").invoke(null)))
            throw new ReflectiveOperationException("not available");
        create = effect.getMethod("create", String.class);
        player = p.getConstructor(effect);
        start = p.getMethod("start", int.class, int.class, int.class);
        stop = p.getMethod("stop");
        Method m = null;
        try {
            m = p.getMethod("updateAmplitude", int.class);
        } catch (NoSuchMethodException ignored) { }
        update = m;
    }

    /**
     * iOS's 80 to 200 Hz and up, as 40 to 53 of RichTap's 0 to 100: there a transient is both
     * strong and short on the two phones measured. From 60 on a PKT110 has a third of its force,
     * from 80 on a Xiaomi 14 Pro half, and at 20 the latter swings for 19 ms, not 5 to 12.
     */
    private static int frequency(float hz) {
        return Math.round(Math.max(40, Math.min(53, 40 + (hz - 80) * 13 / 120)));
    }

    private Object newPlayer(String event) throws ReflectiveOperationException {
        return player.newInstance(create.invoke(null,
                "{\"Metadata\":{\"Version\":1},\"Pattern\":[{\"Event\":" + event + "}]}"));
    }

    private void stopPlaying() throws ReflectiveOperationException {
        if (playing == null) return;
        stop.invoke(playing);
        playing = null;
        until = 0;
    }

    private void disable(String action, Throwable error) {
        Log.w(TAG, action, error);
        failed = true;
        try {
            stopPlaying();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "RichTap stop", e);
        }
    }

    @Override
    public void tap(float strength, float hz) {
        if (failed) {
            super.tap(strength, hz);
            return;
        }
        try {
            Object p = newPlayer(String.format(Locale.ROOT, "{\"Type\":\"transient\",\"RelativeTime\":0,"
                    + "\"Parameters\":{\"Intensity\":%d,\"Frequency\":%d}}",
                    Math.max(1, Math.round(100 * (float) Math.sqrt(strength))), frequency(hz)));
            start.invoke(p, 1, 0, 255);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            disable("RichTap tap", e);
            super.tap(strength, hz);
        }
    }

    @Override
    public void sustain(float strength, float hz) {
        if (failed) {
            super.sustain(strength, hz);
            return;
        }
        long now = SystemClock.uptimeMillis();
        try {
            // An event of full intensity, and the strength as the amplitude it is played at: that
            // one can change while it plays, where RichTap has a call for it. Where not, a new
            // event takes its place, which is felt: only for a change that is too.
            if (playing != null && until - now > 2 * HapticDetector.AGAIN_MS) {
                if (update != null) {
                    if (amplitude(strength) != amplitude(strengthNow)) {
                        update.invoke(playing, amplitude(strength));
                        strengthNow = strength;
                    }
                    return;
                }
                if (Math.abs(strength - strengthNow) < RESTART) return;
            }
            int d = LONGEST_MS;
            // The curve must start and end at 0, or RichTap refuses the event.
            Object next = newPlayer(String.format(Locale.ROOT, "{\"Type\":\"continuous\",\"RelativeTime\":0,\"Duration\":%d,"
                    + "\"Parameters\":{\"Intensity\":100,\"Frequency\":%d,\"Curve\":["
                    + "{\"Time\":0,\"Intensity\":0,\"Frequency\":0},{\"Time\":1,\"Intensity\":1,\"Frequency\":0},"
                    + "{\"Time\":%d,\"Intensity\":1,\"Frequency\":0},{\"Time\":%d,\"Intensity\":0,\"Frequency\":0}]}}",
                    d, frequency(hz), d - 1, d));
            stopPlaying();
            playing = next;
            start.invoke(playing, 1, 0, amplitude(strength));
            until = now + d;
            strengthNow = strength;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            disable("RichTap vibration", e);
            super.sustain(strength, hz);
        }
    }

    @Override
    public void sustainEnd() {
        super.sustainEnd();
        try {
            stopPlaying();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "RichTap stop", e);
            failed = true;
        }
    }
}
