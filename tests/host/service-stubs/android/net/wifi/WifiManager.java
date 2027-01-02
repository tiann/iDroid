// SPDX-License-Identifier: GPL-3.0-or-later

package android.net.wifi;

public class WifiManager {
    public static final int WIFI_MODE_FULL_HIGH_PERF = 3;

    public WifiLock createWifiLock(int mode, String tag) { return new WifiLock(); }

    public static final class WifiLock {
        private boolean held;
        public void acquire() { held = true; }
        public void release() { held = false; }
        public boolean isHeld() { return held; }
    }
}
