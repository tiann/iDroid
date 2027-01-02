// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorManager;
import android.net.LocalServerSocket;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class MotionLinkTest {
    private static int failures;

    private static float angleDiff(float a, float b) {
        float d = Math.abs(a - b) % 360f;
        return d > 180f ? 360f - d : d;
    }

    private static void check(boolean ok, String label) {
        if (!ok) {
            System.err.println("FAIL: " + label);
            failures++;
        } else {
            System.out.println("ok: " + label);
        }
    }

    private static float legacyHeading(float[] portrait) {
        float[] matrix = new float[9];
        float[] angles = new float[3];
        SensorManager.getRotationMatrixFromVector(matrix, portrait);
        SensorManager.getOrientation(matrix, angles);
        return (float) ((Math.toDegrees(angles[0]) + 360.0) % 360.0);
    }

    // Quaternion multiplication for [w, x, y, z].
    private static float[] mul(float[] a, float[] b) {
        return new float[] {
            a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
            a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
            a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
            a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0],
        };
    }

    private static float[] axisAngle(float ax, float ay, float az, double deg) {
        double half = Math.toRadians(deg) * 0.5;
        float s = (float) Math.sin(half);
        return new float[] { (float) Math.cos(half), ax * s, ay * s, az * s };
    }

    private static void testUnavailableFlags() {
        float[] portrait = { 0f, 0f, 0f, 1f };
        check(MotionLink.headingFromEnu(false, true, portrait) == -1f,
                "non-magnetic rotation returns -1");
        check(MotionLink.headingFromEnu(true, false, portrait) == -1f,
                "missing rotation sample returns -1");
        check(MotionLink.headingFromEnu(false, false, portrait) == -1f,
                "non-magnetic and missing sample returns -1");
    }

    private static void testFlatAndTiltedHeadings() {
        float[] enu = new float[4];
        float[] headings = { 0f, 90f, 180f, 270f };
        for (float h : headings) {
            float[] qFlat = axisAngle(0f, 0f, 1f, -h);
            MotionAxes.remapQuaternion(MotionAxes.ROTATION_0, qFlat, enu);
            float got = MotionLink.headingFromEnu(true, true, enu);
            float legacy = legacyHeading(enu);
            check(angleDiff(got, h) < 0.1f,
                    "flat heading=" + h + " got=" + got + " legacy=" + legacy);
            check(angleDiff(got, legacy) < 0.1f,
                    "flat matches getOrientation at " + h + " got=" + got + " legacy=" + legacy);
        }

        // Upright portrait (pitch +90 deg around +X): back camera faces heading h.
        for (float h : headings) {
            float[] qUpright = mul(axisAngle(0f, 0f, 1f, -h), axisAngle(1f, 0f, 0f, 90.0));
            MotionAxes.remapQuaternion(MotionAxes.ROTATION_0, qUpright, enu);
            float got = MotionLink.headingFromEnu(true, true, enu);
            float legacy = legacyHeading(enu);
            check(angleDiff(got, h) < 0.5f,
                    "upright heading=" + h + " got=" + got + " (legacy=" + legacy + ")");
        }

        // Tilted 10 deg past vertical (pitch +100 deg around +X, facing North).
        // Legacy getOrientation flips ~180 deg while headingFromEnu stays near 0 deg.
        float[] qPastVertical = mul(axisAngle(0f, 0f, 1f, 0.0), axisAngle(1f, 0f, 0f, 100.0));
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_0, qPastVertical, enu);
        float gotPast = MotionLink.headingFromEnu(true, true, enu);
        float legacyPast = legacyHeading(enu);
        check(angleDiff(gotPast, 0f) < 1.0f,
                "past-vertical +100deg stays near 0: got=" + gotPast + " legacy=" + legacyPast);
        check(angleDiff(legacyPast, 180f) < 1.0f,
                "legacy getOrientation flips to ~180 at +100deg: legacy=" + legacyPast);

        // Landscape-natural tablet/foldable sensor remaps (ROTATION_90 / ROTATION_270).
        float[] qRot90 = mul(axisAngle(0f, 0f, 1f, -90.0), axisAngle(0f, 0f, 1f, 90.0));
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_90, qRot90, enu);
        check(angleDiff(MotionLink.headingFromEnu(true, true, enu), 90f) < 0.5f,
                "ROTATION_90 remapped flat East stays 90");

        float[] qRot270 = mul(axisAngle(0f, 0f, 1f, -90.0), axisAngle(0f, 0f, 1f, -90.0));
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_270, qRot270, enu);
        check(angleDiff(MotionLink.headingFromEnu(true, true, enu), 90f) < 0.5f,
                "ROTATION_270 remapped flat East stays 90");
    }

    private static SensorManager getSensorManager() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
        return (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
    }

    private static MotionLink newMotionLink(SensorManager sm) throws Exception {
        LocalServerSocket sock = new LocalServerSocket(
                "idroid.motion.test." + Process.myUid() + "." + System.nanoTime());
        Constructor<MotionLink> ctor = MotionLink.class.getDeclaredConstructor(
                SensorManager.class, LocalServerSocket.class);
        ctor.setAccessible(true);
        return ctor.newInstance(sm, sock);
    }

    private static SensorEvent makeEvent(Sensor sensor, long ts, int accuracy, float[] vals) throws Exception {
        Constructor<SensorEvent> ctor = SensorEvent.class.getDeclaredConstructor(int.class);
        ctor.setAccessible(true);
        SensorEvent ev = ctor.newInstance(vals.length);
        ev.sensor = sensor;
        ev.timestamp = ts;
        ev.accuracy = accuracy;
        System.arraycopy(vals, 0, ev.values, 0, vals.length);
        return ev;
    }

    private static ByteBuffer sampleOf(MotionLink ml, Method sample) throws Exception {
        synchronized (ml) {
            byte[] buf = (byte[]) sample.invoke(ml);
            check(buf != null && buf.length == 152, "sample() must return 152 bytes");
            return ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    private static void deliverOnWorker(MotionLink ml, Method onSensorChanged, SensorEvent ev) throws Exception {
        Field wf = MotionLink.class.getDeclaredField("worker");
        wf.setAccessible(true);
        Handler h = (Handler) wf.get(ml);
        CountDownLatch done = new CountDownLatch(1);
        final Throwable[] err = new Throwable[1];
        h.post(() -> {
            try {
                onSensorChanged.invoke(ml, ev);
            } catch (Throwable t) {
                err[0] = t;
            } finally {
                done.countDown();
            }
        });
        check(done.await(3, TimeUnit.SECONDS), "timed out waiting for worker sensor delivery");
        if (err[0] != null) throw new RuntimeException("onSensorChanged failed on worker", err[0]);
    }

    private static void testHeadingErrorAndReset() throws Exception {
        if (Looper.myLooper() == null) Looper.prepareMainLooper();
        SensorManager sm = getSensorManager();
        Sensor rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        check(rot != null, "device must expose TYPE_ROTATION_VECTOR");

        MotionLink ml = newMotionLink(sm);
        Method sample = MotionLink.class.getDeclaredMethod("sample");
        sample.setAccessible(true);
        Method stop = MotionLink.class.getDeclaredMethod("stop");
        stop.setAccessible(true);
        Method onSensorChanged = MotionLink.class.getDeclaredMethod("onSensorChanged", SensorEvent.class);
        onSensorChanged.setAccessible(true);
        Field magF = MotionLink.class.getDeclaredField("magnetic");
        magF.setAccessible(true);
        Field errF = MotionLink.class.getDeclaredField("headingError");
        errF.setAccessible(true);

        ByteBuffer initial = sampleOf(ml, sample);
        check((initial.getInt(0) & (1 << 6)) != 0, "expected north-reference bit 6 on initial sample");
        check(initial.getFloat(140) == -1f, "initial heading expected -1, got " + initial.getFloat(140));
        check(initial.getFloat(144) == -1f, "initial headingError expected -1, got " + initial.getFloat(144));

        long deadline = SystemClock.uptimeMillis() + 3000L;
        ByteBuffer live;
        do {
            live = sampleOf(ml, sample);
            if ((live.getInt(0) & (1 << 5)) != 0) break;
            Thread.sleep(20);
        } while (SystemClock.uptimeMillis() < deadline);
        check((live.getInt(0) & (1 << 5)) != 0, "expected live rotation-vector bit 5 within 3000ms");
        System.out.println("LIVE_HW sensor=\"" + rot.getName() + "\" vendor=\"" + rot.getVendor()
                + "\" mask=0x" + Integer.toHexString(live.getInt(0))
                + " heading=" + live.getFloat(140)
                + " headingError=" + live.getFloat(144));

        long baseTs = SystemClock.elapsedRealtimeNanos() + 1_000_000_000L;
        deliverOnWorker(ml, onSensorChanged,
                makeEvent(rot, baseTs, SensorManager.SENSOR_STATUS_ACCURACY_HIGH,
                        new float[]{0f, 0f, 0.5f, 0.8660254f, 0.35f}));
        ByteBuffer valid = sampleOf(ml, sample);
        float expectedDeg = (float) Math.toDegrees(0.35f);
        check(Math.abs(valid.getFloat(144) - expectedDeg) < 0.01f,
                "expected headingError=" + expectedDeg + ", got " + valid.getFloat(144));

        synchronized (ml) {
            stop.invoke(ml);
            check(!magF.getBoolean(ml), "magnetic should be false after stop()");
            check(errF.getFloat(ml) == -1f, "headingError should be -1 after stop(), got " + errF.getFloat(ml));
        }
        ByteBuffer restarted = sampleOf(ml, sample);
        check((restarted.getInt(0) & (1 << 6)) != 0, "expected north-reference bit 6 after restart");
        check(restarted.getFloat(140) == -1f, "restarted heading expected -1, got " + restarted.getFloat(140));
        check(restarted.getFloat(144) == -1f, "restarted headingError expected -1, got " + restarted.getFloat(144));

        long negTs = baseTs + 500_000_000L;
        deliverOnWorker(ml, onSensorChanged,
                makeEvent(rot, negTs, SensorManager.SENSOR_STATUS_ACCURACY_HIGH,
                        new float[]{0f, 0f, 0.5f, 0.8660254f, -0.5f}));
        ByteBuffer negSample = sampleOf(ml, sample);
        check(negSample.getLong(56) == negTs, "negative accuracy event was not processed");
        check(negSample.getFloat(144) == -1f, "negative headingError should normalize to -1");

        long infTs = baseTs + 1_000_000_000L;
        deliverOnWorker(ml, onSensorChanged,
                makeEvent(rot, infTs, SensorManager.SENSOR_STATUS_ACCURACY_HIGH,
                        new float[]{0f, 0f, 0.5f, 0.8660254f, Float.POSITIVE_INFINITY}));
        ByteBuffer infSample = sampleOf(ml, sample);
        check(infSample.getLong(56) == infTs,
                "+Infinity event was not processed: expected ts=" + infTs + ", got " + infSample.getLong(56));
        check(infSample.getFloat(140) >= 0f && infSample.getFloat(140) < 360f,
                "+Infinity heading should remain valid, got " + infSample.getFloat(140));
        check(infSample.getFloat(144) == -1f, "+Infinity headingError should normalize to -1");

        long nanTs = baseTs + 2_000_000_000L;
        deliverOnWorker(ml, onSensorChanged,
                makeEvent(rot, nanTs, SensorManager.SENSOR_STATUS_ACCURACY_HIGH,
                        new float[]{0f, 0f, 0.5f, 0.8660254f, Float.NaN}));
        ByteBuffer nanSample = sampleOf(ml, sample);
        check(nanSample.getLong(56) == nanTs,
                "NaN event was not processed: expected ts=" + nanTs + ", got " + nanSample.getLong(56));
        check(nanSample.getFloat(140) >= 0f && nanSample.getFloat(140) < 360f,
                "NaN heading should remain valid, got " + nanSample.getFloat(140));
        check(nanSample.getFloat(144) == -1f, "NaN headingError should normalize to -1");

        synchronized (ml) {
            stop.invoke(ml);
        }
    }

    public static void main(String[] args) throws Exception {
        testUnavailableFlags();
        testFlatAndTiltedHeadings();
        testHeadingErrorAndReset();
        if (failures > 0) {
            System.err.println(failures + " failed");
            System.exit(1);
        }
        System.out.println("MotionLinkTest: ok");
        System.exit(0);
    }
}
