// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;
import java.util.Set;

/**
 * A download that is running keeps the device it was started for: a device switch in Settings
 * while it runs must not move the rest of its bytes, or its progress, to another device.
 * Run with app_process and the panel classes. No server and no firmware needed.
 */
public final class FirmwareDeviceTest {
    private static final class EmptyPrefs implements SharedPreferences {
        @Override public Map<String, ?> getAll() { return null; }
        @Override public String getString(String key, String def) { return def; }
        @Override public Set<String> getStringSet(String key, Set<String> def) { return def; }
        @Override public int getInt(String key, int def) { return def; }
        @Override public long getLong(String key, long def) { return def; }
        @Override public float getFloat(String key, float def) { return def; }
        @Override public boolean getBoolean(String key, boolean def) { return def; }
        @Override public boolean contains(String key) { return false; }
        @Override public Editor edit() { throw new UnsupportedOperationException(); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
    }

    private static void check(String what, boolean ok) {
        if (!ok) throw new AssertionError(what);
    }

    public static void main(String[] args) throws IOException {
        File home = Files.createTempDirectory("device").toFile();
        Context context = new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return home; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return new EmptyPrefs();
            }
        };
        File phoneDir = new File(Device.PHONE.home(context), "firmware");
        File watchDir = new File(Device.WATCH.home(context), "firmware");
        // A test that cannot tell the two apart would pass whatever the code did.
        check("the two devices' firmware directories differ", !phoneDir.equals(watchDir));

        // Started for the phone, then the app becomes the watch.
        Device.select(context, Device.PHONE);
        FirmwareDownload forPhone = new FirmwareDownload(context, true);
        check("a phone download writes to the phone's firmware", phoneDir.equals(forPhone.firmwareDir()));
        Device.select(context, Device.WATCH);
        check("the app is the watch now", Device.current(context) == Device.WATCH);
        check("a phone download keeps the phone's firmware after the switch",
                phoneDir.equals(forPhone.firmwareDir()));

        // And the other way round, built while the watch is current.
        FirmwareDownload forWatch = new FirmwareDownload(context, true);
        check("a watch download writes to the watch's firmware", watchDir.equals(forWatch.firmwareDir()));
        Device.select(context, Device.PHONE);
        check("the app is the phone now", Device.current(context) == Device.PHONE);
        check("a watch download keeps the watch's firmware after the switch",
                watchDir.equals(forWatch.firmwareDir()));
        check("the phone's download did not follow either", phoneDir.equals(forPhone.firmwareDir()));

        System.out.println("FirmwareDeviceTest passed");
    }
}
