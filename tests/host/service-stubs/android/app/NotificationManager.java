// SPDX-License-Identifier: GPL-3.0-or-later

package android.app;

import java.util.ArrayList;
import java.util.List;

public class NotificationManager {
    public static final int IMPORTANCE_LOW = 2;
    public final List<Integer> cancelled = new ArrayList<>();
    public int notified;

    public void createNotificationChannel(NotificationChannel channel) {}
    public void notify(int id, Notification notification) { notified++; }
    public void cancel(int id) { cancelled.add(id); }
}
