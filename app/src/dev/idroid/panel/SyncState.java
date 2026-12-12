// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Properties;

/**
 * What a sync to iOS has sent, kept in the root of the device it went to
 * (private/var/idroid/NAME.sync): another device, or the same one with its firmware installed
 * again, starts with nothing sent, as it has received nothing.
 */
final class SyncState {
    private static final String TAG = "iDroid";
    private final File file;
    final Properties values = new Properties();

    SyncState(File home, String name) {
        file = new File(home, "root/private/var/idroid/" + name + ".sync");
        try (InputStream in = new FileInputStream(file)) {
            values.load(in);
        } catch (IOException e) {
            // none yet: nothing sent
        }
    }

    void save() {
        File fresh = new File(file.getPath() + ".new");
        try {
            file.getParentFile().mkdirs();
            try (OutputStream out = new FileOutputStream(fresh)) {
                values.store(out, null);
            }
            if (!fresh.renameTo(file)) throw new IOException("cannot put " + file + " in place");
        } catch (IOException e) {
            Log.w(TAG, "cannot keep " + file, e);
            fresh.delete();
        }
    }
}
