// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.service.notification.StatusBarNotification;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Opt-in, one-way alerts from the running iPhone. No Android notification-listener access. */
public final class GuestAlerts extends Service {
    static final int REQUEST = 397;
    private static final String KEY = "guestAlerts";
    private static final String CHANNEL = "ios_delivery", STATUS = "ios_relay";
    private static final int SERVICE_ID = 27, ALERT_ID = 28;
    private static final String TAG = "guest-alert:";
    private static final int MASK = FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO |
            FileObserver.MOVED_FROM | FileObserver.DELETE | FileObserver.CREATE | FileObserver.DELETE_SELF;

    static boolean enabled(Context c) {
        return c.getSharedPreferences("panel", 0).getBoolean(KEY, false);
    }

    private static boolean permitted(Context c) {
        NotificationManager m = c.getSystemService(NotificationManager.class);
        NotificationChannel delivery = m.getNotificationChannel(CHANNEL);
        return m.areNotificationsEnabled() &&
                (delivery == null || delivery.getImportance() != NotificationManager.IMPORTANCE_NONE) &&
                (Build.VERSION.SDK_INT < 33 || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED);
    }

    static void toggle(Activity a, boolean on, Runnable refresh) {
        if (!on) {
            permission(a, false);
            refresh.run();
            return;
        }
        new AlertDialog.Builder(a, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.guest_alerts).setMessage(R.string.guest_alert_consent)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, which) -> {
                    if (Build.VERSION.SDK_INT >= 33 && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED)
                        a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST);
                    else {
                        permission(a, true);
                        refresh.run();
                    }
                }).show();
    }

    static void permission(Context c, boolean on) {
        if (on && !permitted(c)) {
            Toast.makeText(c, R.string.guest_alert_denied, Toast.LENGTH_LONG).show();
            on = false;
        }
        c.getSharedPreferences("panel", 0).edit().putBoolean(KEY, on).apply();
        if (!on) {
            stop(c);
            return;
        }
        // 设置与 iPhone 面板是两个任务。只要客体在运行，关闭设置不应停止服务。
        Context app = c.getApplicationContext();
        new Thread(() -> {
            if (Kernel.phoneRunning(app))
                new Handler(android.os.Looper.getMainLooper()).post(() -> resume(app));
        }, "check iPhone alerts").start();
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, GuestAlerts.class));
        clear(c.getSystemService(NotificationManager.class));
    }

    static void resume(Context c) {
        if (Device.current(c) != Device.PHONE || !enabled(c)) return;
        if (!permitted(c)) { permission(c, false); return; }
        try {
            c.startForegroundService(new Intent(c, GuestAlerts.class));
        } catch (IllegalStateException | SecurityException e) {
            permission(c, false);
            Toast.makeText(c, R.string.guest_alert_denied, Toast.LENGTH_LONG).show();
        }
    }

    private static void clear(NotificationManager m) {
        for (StatusBarNotification n : m.getActiveNotifications()) {
            if (n.getId() == ALERT_ID && n.getTag() != null && n.getTag().startsWith(TAG))
                m.cancel(n.getTag(), ALERT_ID);
        }
    }

    private final HandlerThread thread = new HandlerThread("iOS alerts");
    private final Map<File, FileObserver> observers = new HashMap<>();
    private final Handler main = new Handler(android.os.Looper.getMainLooper());
    private Handler worker;
    private File directory;
    private NotificationManager manager;
    private PendingIntent open;
    private volatile boolean stopped;
    private volatile Process currentReader;
    private boolean started;
    private Map<String, Set<String>> known;
    private final Set<String> posted = new HashSet<>();
    private final Runnable scan = this::scan;

    @Override public IBinder onBind(Intent unused) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        manager = getSystemService(NotificationManager.class);
        open = PendingIntent.getActivity(this, 27, new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        manager.createNotificationChannel(new NotificationChannel(STATUS, getString(R.string.guest_alert_service),
                NotificationManager.IMPORTANCE_LOW));
        NotificationChannel channel = new NotificationChannel(CHANNEL, getString(R.string.guest_alerts),
                NotificationManager.IMPORTANCE_DEFAULT);
        channel.setSound(null, null);  // The guest already plays its own alert sound.
        channel.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        manager.createNotificationChannel(channel);
        directory = new File(getFilesDir(), "root/private/var/mobile/Library/UserNotifications");
        thread.start();
        worker = new Handler(thread.getLooper());
    }

    private Notification.Builder card(String channel, String title, String detail) {
        return new Notification.Builder(this, channel)
                .setContentTitle(title).setContentText(detail).setSmallIcon(R.drawable.ic_guest_alert)
                .setContentIntent(open).setVisibility(Notification.VISIBILITY_SECRET)
                .setShowWhen(true).setOnlyAlertOnce(true);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!enabled(this) || !permitted(this) || Device.current(this) != Device.PHONE) {
            stopSelf(); return START_NOT_STICKY;
        }
        if (!started) {
            started = true;
            startForeground(SERVICE_ID, card(STATUS, getString(R.string.guest_alert_service),
                    getString(R.string.guest_alert_running)).setOngoing(true)
                    .setGroup("ios-relay-status").setShowWhen(false).build());
            clear(manager);
            worker.post(scan);
            worker.postDelayed(checkGuest, 30000);
        }
        return START_NOT_STICKY;
    }

    // Stop when the guest exits or the permission goes away, even without a file event.
    private final Runnable checkGuest = new Runnable() {
        @Override public void run() {
            if (stopped) return;
            if (!enabled(GuestAlerts.this) || !permitted(GuestAlerts.this) || !Kernel.phoneRunning(GuestAlerts.this)) {
                stopSelf();
                return;
            }
            worker.postDelayed(this, 30000);
        }
    };

    @SuppressWarnings("deprecation")
    private void watch(File dir) {
        if (observers.containsKey(dir)) return;
        FileObserver observer = new FileObserver(dir.getPath(), MASK) {
            @Override public void onEvent(int event, String name) {
                if (stopped) return;
                if (name != null && !(name.equals("DeliveredNotifications.plist") ||
                        name.equals("Library.plist") || (dir.equals(directory) && name.length() == 36))) return;
                worker.removeCallbacks(scan);
                worker.postDelayed(scan, 180);
            }
        };
        observers.put(dir, observer);
        observer.startWatching();
    }

    // File replacements can arrive in bursts. The first snapshot establishes a baseline.
    private void scan() {
        if (stopped) return;
        if (!permitted(this) || Device.current(this) != Device.PHONE) {
            stopSelf(); return;
        }
        File[] dirs = directory.listFiles();
        if (dirs == null) { worker.postDelayed(scan, 4000); return; }
        watch(directory);
        for (File dir : dirs) {
            if (dir.getName().length() == 36 && dir.isDirectory() && !java.nio.file.Files.isSymbolicLink(dir.toPath()))
                watch(dir);
        }
        for (File dir : new HashSet<>(observers.keySet())) {
            if (!dir.isDirectory()) observers.remove(dir).stopWatching();
        }
        Process reader = null;
        try {
            reader = new ProcessBuilder(getApplicationInfo().nativeLibraryDir + "/libfwprep.so",
                    "notices", directory.getPath()).start();
            currentReader = reader;
            Process running = reader;
            main.postDelayed(() -> {
                if (currentReader == running && running.isAlive()) running.destroyForcibly();
            }, 4000);
            Map<String, Set<String>> now = new HashMap<>();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(reader.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null && !stopped) {
                    String[] pair = line.split(" ");
                    if (pair.length != 2) continue;
                    if ("?".equals(pair[1]))
                        now.put(pair[0], null); // 暂时不可读，保留这个来源的上次结果。
                    else if (pair[1].matches("[0-9a-f]{32}"))
                        now.computeIfAbsent(pair[0], s -> new HashSet<>()).add(pair[1]);
                }
            }
            if (reader.waitFor(3, TimeUnit.SECONDS) && reader.exitValue() == 0) {
                main.post(() -> update(now));
                return;
            }
        } catch (IOException | InterruptedException ignored) {
            // A guest still preparing its notification library will be retried.
        } finally {
            currentReader = null;
            if (reader != null && reader.isAlive()) reader.destroyForcibly();
        }
        if (!stopped) worker.postDelayed(scan, 4000);
    }

    private String source(String bundle) {
        switch (bundle) {
            case "com.apple.mobiletimer": return getString(R.string.guest_alert_clock);
            case "com.apple.mobilecal": return getString(R.string.guest_alert_calendar);
            case "com.apple.reminders": return getString(R.string.guest_alert_reminders);
            default: return bundle.substring(bundle.lastIndexOf('.') + 1);
        }
    }

    private void update(Map<String, Set<String>> now) {
        if (stopped || !enabled(this) || !permitted(this)) return;
        if (known != null) {
            for (String app : new HashSet<>(posted)) {
                if (now.containsKey(app)) continue;
                manager.cancel(TAG + app, ALERT_ID);
                posted.remove(app);
            }
            for (Map.Entry<String, Set<String>> entry : now.entrySet()) {
                String app = entry.getKey();
                Set<String> old = known.get(app);
                if (entry.getValue() == null) {
                    entry.setValue(known.getOrDefault(app, Collections.emptySet()));
                    continue;
                }
                // 首次快照就不可读时，第一次读成功只建立基线，不重放旧通知。
                if (old == null && known.containsKey(app)) continue;
                if (old != null && old.containsAll(entry.getValue())) continue;
                if (!posted.contains(app) && posted.size() >= 20) continue;
                Notification notification = card(CHANNEL, "iOS · " + source(app),
                        getString(app.equals("com.apple.mobiletimer") ?
                                R.string.guest_alert_ringing : R.string.guest_alert_open))
                        .setAutoCancel(true).build();
                manager.notify(TAG + app, ALERT_ID, notification);
                posted.add(app);
            }
        }
        known = now;
    }

    @Override public void onDestroy() {
        stopped = true;
        Process reader = currentReader;
        if (reader != null) reader.destroyForcibly();
        worker.removeCallbacksAndMessages(null);
        worker.post(() -> {
            for (FileObserver o : observers.values()) o.stopWatching();
            observers.clear();
            thread.quitSafely();
        });
        clear(manager);
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
