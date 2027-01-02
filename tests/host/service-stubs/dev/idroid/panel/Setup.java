// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

class Setup {
    static String bytes(long n) { return n + " B"; }
    static String duration(android.content.Context c, long millis) { return millis + " ms"; }
    static String waitingForWifi(android.content.Context c) { return "waiting"; }
}
