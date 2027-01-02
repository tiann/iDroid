// SPDX-License-Identifier: GPL-3.0-or-later

package android.app;

import android.content.Context;
import android.content.Intent;

public class Notification {
    public static class Builder {
        public Builder(Context context, String channelId) {}
        public Builder setSmallIcon(int icon) { return this; }
        public Builder setContentTitle(CharSequence title) { return this; }
        public Builder setContentText(CharSequence text) { return this; }
        public Builder setProgress(int max, int progress, boolean indeterminate) { return this; }
        public Builder setOngoing(boolean ongoing) { return this; }
        public Builder setOnlyAlertOnce(boolean onlyAlertOnce) { return this; }
        public Builder setContentIntent(PendingIntent intent) { return this; }
        public Builder addAction(Action action) { return this; }
        public Notification build() { return new Notification(); }
    }

    public static class Action {
        public static class Builder {
            public Builder(android.graphics.drawable.Icon icon, CharSequence title, PendingIntent intent) {}
            public Action build() { return new Action(); }
        }
    }
}
