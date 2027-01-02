// SPDX-License-Identifier: GPL-3.0-or-later

package android.os;

public class SystemClock {
    public static long uptimeMillis() { return System.nanoTime() / 1000000L; }
}
