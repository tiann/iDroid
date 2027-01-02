// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** What macOS says of the device it runs on, in System Settings' About: its chip and its name. */
final class MacAbout {
    private MacAbout() {}

    /** ikernel's --mac-chip; empty where Android does not say. */
    static String chip() {
        return Build.VERSION.SDK_INT >= 31 ? chip(Build.SOC_MANUFACTURER, Build.SOC_MODEL) : "";
    }

    static String chip(String maker, String model) {
        maker = known(maker);
        model = known(model);
        if (model.isEmpty() || maker.isEmpty()
                || model.toLowerCase(java.util.Locale.ROOT).startsWith(maker.toLowerCase(java.util.Locale.ROOT))) return model;
        return maker + " " + model;
    }

    private static String known(String s) {
        return s == null || s.equals(Build.UNKNOWN) ? "" : s.trim();
    }

    /** The device's name in Android's settings: ikernel's --mac-name. */
    static String name(Context c) {
        String name = Settings.Global.getString(c.getContentResolver(), Settings.Global.DEVICE_NAME);
        return name == null || name.trim().isEmpty() ? Build.MODEL : name.trim();
    }

    /** That name for fwprep (nameMac): macOS's computer name until it has one. */
    static void saveName(Context c, File home) {
        File file = new File(home, "device-name"), tmp = new File(home, "device-name.tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(name(c).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w("iDroid", "cannot write the device's name: " + e);
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) tmp.delete();
    }
}
