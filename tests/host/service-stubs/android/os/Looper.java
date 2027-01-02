// SPDX-License-Identifier: GPL-3.0-or-later

package android.os;

public class Looper {
    private static final Looper MAIN = new Looper();
    public static Looper getMainLooper() { return MAIN; }
}
