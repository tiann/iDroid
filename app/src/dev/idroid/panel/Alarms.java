// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.util.Log;

/**
 * iOS's Clock alarms and running timers, kept by Android: the alarms module of the host bridges' daemon
 * (guest/hostd/alarms.m) writes the enabled alarms' next times; this keeps the list and sets an
 * Android alarm clock for the earliest. When it goes off and iOS is not running (the app was
 * closed, or the phone restarted), it rings as an alarm notification that opens iOS; while iOS
 * runs, iOS's own alarm rings and this stays quiet. The next is set as the list says, again at
 * Android's start (RECEIVE_BOOT_COMPLETED). It is the app process's (Notifications' bridge),
 * not the activity's, so a change iOS writes after the app leaves the screen still counts.
 * Without the exact alarm permission (Android 12+, SCHEDULE_EXACT_ALARM not granted) the
 * alarm is inexact and can come late; one more than LATE late is not rung, but a later one
 * still within LATE is (an inexact delivery can cover several). Each device keeps its own
 * list, and a device switch sets the Android alarm from the new device's (Kernel.switchTo).
 */
final class Alarms implements HostBridge.Handler {
    static final String FILE = "alarms";
    private static final String TAG = "iDroid";
    private static final String CHANNEL = "ios-alarms";
    private static final String ACTION = "dev.idroid.panel.IOS_ALARM";
    private static final long LATE = 10 * 60_000L;  // an alarm missed by more than this is not rung
    private static final String TIMER = "\u0000timer";  // a timer with no title of its own

    private final Context context;
    private final String key;  // the device whose bridge this is: its list

    Alarms(Context c) {
        context = c.getApplicationContext();
        key = key(context);
    }

    @Override
    public void onText(String text) {
        prefs(context).edit().putString(key, text).apply();
        schedule(context);
    }

    /** The current device's list's key. */
    private static String key(Context c) {
        return "list:" + Device.current(c).name();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("alarms", Context.MODE_PRIVATE);
    }

    /** The earliest alarm after `after`: {time, title}, or null. */
    private static String[] next(Context c, long after) {
        return pick(c, after, Long.MAX_VALUE, true);
    }

    /** The earliest (or latest) alarm in (after, until]: {time, title}, or null. */
    private static String[] pick(Context c, long after, long until, boolean earliest) {
        String list = prefs(c).getString(key(c), "");
        String[] best = null;
        long bestAt = earliest ? Long.MAX_VALUE : Long.MIN_VALUE;
        for (String line : list.split("\n")) {
            String[] f = line.split("\t", -1);
            if (f.length < 4 || !(f[0].equals("1") || f[0].equals("T"))) continue;  // T: a running timer
            long at;
            try {
                at = Long.parseLong(f[2]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (at > after && at <= until && (earliest ? at < bestAt : at > bestAt)) {
                bestAt = at;
                best = new String[] {f[2], f[3].isEmpty() && f[0].equals("T") ? TIMER : f[3]};
            }
        }
        return best;
    }

    private static PendingIntent ring(Context c, String title, long at) {
        Intent i = new Intent(c, Ringer.class).setAction(ACTION).putExtra("title", title).putExtra("at", at);
        return PendingIntent.getBroadcast(c, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static PendingIntent open(Context c) {
        return PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
    }

    /** Sets (or clears) the Android alarm for the earliest of iOS's alarms still ahead. */
    static void schedule(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return;
        String[] n = next(c, System.currentTimeMillis());
        if (n == null) {
            am.cancel(ring(c, "", 0));
            return;
        }
        long at = Long.parseLong(n[0]);
        PendingIntent pi = ring(c, n[1], at);
        try {
            if (android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, open(c)), pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);  // inexact: no exact alarm permission
            }
        } catch (SecurityException e) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        }
    }

    /** The alarm going off, and Android's start (to set it again). */
    public static final class Ringer extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            Context c = context.getApplicationContext();
            PendingResult result = goAsync();  // Kernel.running asks the panel's port: not on the main thread
            new Thread(() -> {
                try {
                    if (ACTION.equals(intent.getAction())) {
                        // An inexact alarm (no exact alarm permission) can come late, and only
                        // the earliest was set: of the alarms due since the last delivery, the
                        // latest within LATE rings (one more than LATE late does not). The
                        // next is set either way.
                        long now = System.currentTimeMillis();
                        SharedPreferences p = prefs(c);
                        long handled = p.getLong("handled:" + Device.current(c).name(), 0);
                        String[] due = pick(c, Math.max(handled, now - LATE), now, false);
                        p.edit().putLong("handled:" + Device.current(c).name(), now).apply();
                        if (due != null && !Kernel.running(c)) notifyAlarm(c, due[1]);
                    }
                    schedule(c);
                } finally {
                    result.finish();
                }
            }, "alarms").start();
        }
    }

    private static void notifyAlarm(Context c, String title) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, c.getString(R.string.ios_alarm_channel),
                NotificationManager.IMPORTANCE_HIGH);
        Uri sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        ch.setSound(sound, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
        ch.enableVibration(true);
        nm.createNotificationChannel(ch);
        PendingIntent open = open(c);
        Notification.Builder b = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(TIMER.equals(title) ? c.getString(R.string.ios_timer_title)
                        : title.isEmpty() ? c.getString(R.string.ios_alarm_title) : title)
                .setContentText(c.getString(R.string.ios_alarm_text))
                .setCategory(Notification.CATEGORY_ALARM)
                .setContentIntent(open)
                .setFullScreenIntent(open, true)
                .setAutoCancel(true);
        Notification n = b.build();
        n.flags |= Notification.FLAG_INSISTENT;  // the sound repeats until it is seen
        try {
            nm.notify(CHANNEL.hashCode(), n);
        } catch (SecurityException e) {
            Log.w(TAG, "alarms: cannot notify", e);
        }
    }
}
