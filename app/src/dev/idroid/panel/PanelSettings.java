// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;

final class PanelSettings {
    static final String SOUND = "sound", KEEP_ON = "keep-on", BACK_HOME = "back-home";

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    // Also used by command-line boots of the app. One setting for both interfaces.
    private static File cpuMarker(Context c) { return new File(Kernel.home(c), "no-gpu"); }
    static boolean cpuOnly(Context c) { return cpuMarker(c).exists(); }
    static void cpuOnly(Context c, boolean cpu) throws IOException {
        File marker = cpuMarker(c);
        if (cpu) marker.createNewFile();
        else if (marker.exists() && !marker.delete()) throw new IOException("cannot remove " + marker);
    }

    private PanelSettings() { }
}
