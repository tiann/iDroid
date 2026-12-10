// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

/**
 * This phone's accelerometer, gyroscope and magnetometer as the iPhone's (kernel/hostlink.h):
 * each is on while iOS wants its samples, at the rate it wants them, and its samples go over the
 * panel link in iOS's terms. Android's and iOS's axes are the same (x to the right, y to the top
 * of the screen, z out of it); Android's accelerometer gives the force that holds the phone up in
 * m/s², iOS's the acceleration in g, the other way round. Gyroscope and magnetometer are the
 * uncalibrated ones where the phone has them: CoreMotion's gyro and magnetometer data are the
 * sensors' own, and its device motion takes the bias out itself.
 */
final class MotionSensors implements SensorEventListener {
    static final int ACCELEROMETER = 1, GYRO = 2, MAGNETOMETER = 3;
    // 200 Hz: faster needs HIGH_SAMPLING_RATE_SENSORS (Android 12), and iOS asks 100 at most.
    private static final int FASTEST_US = 5000;
    private static final float G = SensorManager.GRAVITY_EARTH;

    private final SensorManager manager;
    private final PanelLink link;
    private final Sensor[] sensors = new Sensor[4];
    private final int[] micros = new int[4];  // what each is on at; 0: off
    private final HandlerThread thread = new HandlerThread("motion-sensors");
    private final Handler handler;

    MotionSensors(Context context, PanelLink link) {
        this.link = link;
        manager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        sensors[ACCELEROMETER] = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        sensors[GYRO] = first(Sensor.TYPE_GYROSCOPE_UNCALIBRATED, Sensor.TYPE_GYROSCOPE);
        sensors[MAGNETOMETER] = first(Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED, Sensor.TYPE_MAGNETIC_FIELD);
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    private Sensor first(int type, int otherwise) {
        Sensor s = manager.getDefaultSensor(type);
        return s != null ? s : manager.getDefaultSensor(otherwise);
    }

    /** iOS wants a sample of `sensor` every `us` microseconds; 0: none. */
    synchronized void rate(int sensor, int us) {
        if (sensor < 1 || sensor > 3 || sensors[sensor] == null || micros[sensor] == us) return;
        if (micros[sensor] != 0) manager.unregisterListener(this, sensors[sensor]);
        micros[sensor] = us;
        if (us != 0) manager.registerListener(this, sensors[sensor], Math.max(us, FASTEST_US), handler);
    }

    /** All off: the link is gone (a new one says again what it wants). */
    synchronized void off() {
        manager.unregisterListener(this);
        java.util.Arrays.fill(micros, 0);
    }

    void quit() {
        off();
        thread.quitSafely();
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        float[] v = e.values;
        // Sensor events are stamped on elapsedRealtimeNanos' clock, the link's is the
        // monotonic one (System.nanoTime), which stops while the phone sleeps.
        long nanos = e.timestamp - (SystemClock.elapsedRealtimeNanos() - System.nanoTime());
        Sensor s = e.sensor;
        if (s == sensors[ACCELEROMETER]) link.sensor(nanos, ACCELEROMETER, -v[0] / G, -v[1] / G, -v[2] / G);
        else if (s == sensors[GYRO]) link.sensor(nanos, GYRO, v[0], v[1], v[2]);
        else if (s == sensors[MAGNETOMETER]) link.sensor(nanos, MAGNETOMETER, v[0], v[1], v[2]);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
