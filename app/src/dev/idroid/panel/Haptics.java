// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;

/**
 * Plays iOS's haptic events on this device's motor. A tap is a primitive of its strength where
 * the motor has those (the light one only for a light and sharp tap), otherwise a short pulse
 * of that strength, otherwise one of Android's three clicks. Without a motor nothing happens.
 */
@SuppressWarnings("deprecation")  // the calls that every Android from 8 on has
class Haptics implements HapticDetector.Sink {
    static final String TAG = "iDroidHaptic";
    /** iOS's taps up to here are dull ones, above sharp: the middle of its 80 to 300 Hz. */
    private static final float SHARP_HZ = 180;
    private static final int LONG_MS = 10_000;  // a vibration's pulse, renewed before it ends
    // Not touch feedback, which Android's own setting turns off: iOS has its settings.
    private static final AudioAttributes ATTRIBUTES = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();

    private final Vibrator vibrator;
    private final boolean amplitude, primitives;
    private long until;      // when the vibration under way ends by itself; 0: none
    private int amplitudeNow;

    Haptics(Context c) {
        vibrator = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
        amplitude = vibrator.hasAmplitudeControl();
        primitives = Build.VERSION.SDK_INT >= 30 && vibrator.areAllPrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_CLICK, VibrationEffect.Composition.PRIMITIVE_TICK);
    }

    private void play(VibrationEffect e) {
        try {
            vibrator.vibrate(e, ATTRIBUTES);
        } catch (RuntimeException x) {
            Log.w(TAG, "vibrate", x);
        }
    }

    private static int amplitude(float strength) {
        return Math.max(1, Math.min(255, Math.round(255 * strength)));
    }

    @Override
    public void tap(float strength, float hz) {
        boolean sharp = hz >= SHARP_HZ;
        if (primitives) {
            play(VibrationEffect.startComposition().addPrimitive(sharp && strength < 0.5f
                    ? VibrationEffect.Composition.PRIMITIVE_TICK : VibrationEffect.Composition.PRIMITIVE_CLICK,
                    Math.max(0.05f, Math.min(1, strength))).compose());
        } else if (amplitude) {
            play(VibrationEffect.createOneShot(sharp ? 8 : 12, amplitude(strength)));
        } else if (Build.VERSION.SDK_INT >= 29) {
            play(VibrationEffect.createPredefined(strength < 0.45f ? VibrationEffect.EFFECT_TICK
                    : strength < 0.85f ? VibrationEffect.EFFECT_CLICK : VibrationEffect.EFFECT_HEAVY_CLICK));
        } else {
            play(VibrationEffect.createOneShot(Math.round(8 + 14 * strength), VibrationEffect.DEFAULT_AMPLITUDE));
        }
    }

    @Override
    public void sustain(float strength, float hz) {
        long now = SystemClock.uptimeMillis();
        int a = amplitude ? amplitude(strength) : VibrationEffect.DEFAULT_AMPLITUDE;
        // What plays already, and until after the detector's next word, is left alone: each pulse
        // starts the motor anew.
        if (a == amplitudeNow && until - now > 2 * HapticDetector.AGAIN_MS) return;
        play(VibrationEffect.createOneShot(LONG_MS, a));
        amplitudeNow = a;
        until = now + LONG_MS;
    }

    @Override
    public void sustainEnd() {
        if (until != 0) vibrator.cancel();
        until = 0;
    }
}
