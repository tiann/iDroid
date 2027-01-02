// SPDX-License-Identifier: GPL-3.0-or-later

package android.os;

public class PowerManager {
    public static final int PARTIAL_WAKE_LOCK = 1;

    public WakeLock newWakeLock(int levelAndFlags, String tag) { return new WakeLock(); }

    public static final class WakeLock {
        private boolean held;
        public void acquire() { held = true; }
        public void release() { held = false; }
        public boolean isHeld() { return held; }
    }
}
