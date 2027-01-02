// SPDX-License-Identifier: GPL-3.0-or-later

package android.app;

import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/**
 * Stands in for Android's Service. No Android runtime here, so the test calls the lifecycle
 * methods itself, the way the system would.
 */
public class Service extends Context {
    public static final int START_NOT_STICKY = 2;
    public static final int STOP_FOREGROUND_REMOVE = 1;

    public final java.util.List<String> foreground = new java.util.ArrayList<>();
    public int stopped;
    private Context base;

    protected void attachBaseContext(Context base) { this.base = base; }

    public Context base() { return base; }

    public int onStartCommand(Intent intent, int flags, int startId) { return START_NOT_STICKY; }

    public void onTimeout(int startId, int fgsType) {}

    public IBinder onBind(Intent intent) { return null; }

    public final void startForeground(int id, Notification notification) {
        foreground.add("startForeground:" + id);
    }

    public final void startForeground(int id, Notification notification, int foregroundServiceType) {
        foreground.add("startForeground:" + id + ":" + foregroundServiceType);
    }

    public final void stopForeground(int flags) { foreground.add("stopForeground:" + flags); }

    public final void stopSelf() { stopped++; }

    public final void stopSelf(int startId) { stopped++; }
}
