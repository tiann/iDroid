// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;

/**
 * iOS's notifications in Android's shade: the notifications module of the host bridges'
 * daemon (guest/hostd/notifications.m, which has the format) writes the last ones iOS
 * showed, and what is new is posted here, from the app's process for as long as it runs
 * (iOS keeps running behind other apps). While iOS is on the screen it shows its own, and
 * none is posted. One iOS takes away goes from the shade too. Tapping one opens iOS.
 */
final class Notifications implements HostBridge.Handler {
    static final String FILE = "notifications";
    private static final String CHANNEL = "ios";
    private static Notifications instance;
    private static volatile boolean shown;  // MainActivity is on the screen

    private final Context context;
    private final SharedPreferences prefs;
    private final HostBridge bridge;
    private final java.io.File home;  // the device whose files the bridge watches
    private final String seqKey;
    private long seq;  // the newest handled, kept across app processes

    private Notifications(Context c) {
        context = c.getApplicationContext();
        home = Kernel.home(context);
        seqKey = "seq:" + home.getName();  // each device's daemon numbers its own
        prefs = context.getSharedPreferences("notifications", Context.MODE_PRIVATE);
        seq = prefs.getLong(seqKey, 0);
        bridge = new HostBridge(context);
        bridge.on(FILE, this);
        bridge.on(Alarms.FILE, new Alarms(context));  // the process's, as notifications: not the window's
    }

    /**
     * Starts watching the current device's files, once a process; a later call only says
     * whether iOS is on the screen, unless the device has changed (a switch in Settings
     * recreates the activity in the same process): then the bridge moves to the new one.
     */
    static synchronized void start(Context c, boolean onScreen) {
        shown = onScreen;
        if (instance != null && !instance.home.equals(Kernel.home(c))) stop();
        if (instance == null) {
            instance = new Notifications(c);
            instance.bridge.start();
        }
    }

    /** Stops watching (a device switch): the next start watches the device then current. */
    static synchronized void stop() {
        if (instance == null) return;
        instance.bridge.stop();
        instance = null;
    }

    static void shown(boolean onScreen) {
        shown = onScreen;
    }

    static boolean permitted(Context c) {
        return android.os.Build.VERSION.SDK_INT < 33 ||
                c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public synchronized void onText(String text) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        // A fresh install: what iOS showed more than ten minutes ago is old news (hostd's
        // numbers start at its start time in ms). Before, the whole first file was skipped,
        // and with it the first notifications this app ever saw.
        long floor = seq != 0 ? seq : System.currentTimeMillis() - 10 * 60 * 1000L;
        long newest = seq;
        for (String line : text.split("\n")) {
            String[] f = line.split("\t", -1);
            if (f.length < 9 || !f[0].equals("1")) continue;
            long s;
            try {
                s = Long.parseLong(f[1]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (s <= floor) continue;
            newest = Math.max(newest, s);
            if (nm == null) continue;
            int id = ("ios:" + f[3]).hashCode();
            if (f[2].equals("remove")) {
                nm.cancel(id);
            } else if (f[2].equals("post")) {
                if (shown) android.util.Log.i("iDroid", "notification from " + f[4] + ": iOS is on the screen, not posted");
                else if (!permitted(context)) android.util.Log.w("iDroid", "notification from " + f[4] + ": no POST_NOTIFICATIONS permission");
                else {
                    post(nm, id, f[4], unescape(f[5]), unescape(f[6]), unescape(f[7]), unescape(f[8]));
                    android.util.Log.i("iDroid", "notification from " + f[4] + " posted");
                }
            }
        }
        if (newest != seq) {
            seq = newest;
            prefs.edit().putLong(seqKey, seq).apply();
        }
    }

    private void post(NotificationManager nm, int id, String section, String app, String title, String subtitle, String message) {
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, context.getString(R.string.ios_notification_channel),
                NotificationManager.IMPORTANCE_HIGH));
        // A tap opens the app it is from (IosApps), or iOS as it is.
        Intent target = IosApps.off(context) || section.isEmpty()
                ? new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                : new Intent(context, IosApps.Launch.class).setAction(Intent.ACTION_VIEW)
                        .putExtra(IosApps.EXTRA_BUNDLE, section).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent open = PendingIntent.getActivity(context, id, target,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String head = !title.isEmpty() ? title : app;
        String body = subtitle.isEmpty() ? message : message.isEmpty() ? subtitle : subtitle + "\n" + message;
        Notification n = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setSubText(app)
                .setContentTitle(head)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(open)
                .setGroup(section.isEmpty() ? null : "ios:" + section)
                .setLargeIcon(section.isEmpty() ? null : IosApps.icon(context, section))
                .build();
        nm.notify(id, n);
    }

    private static String unescape(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                b.append(n == 'n' ? '\n' : n);
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }
}
