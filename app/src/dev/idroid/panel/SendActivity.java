// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;

/**
 * "Send to iOS" in Android's share sheet, for files: they go to the "From Android" folder of
 * On My iPhone in iOS's Files app (IosFiles). Nothing of its own shows; a toast says what
 * happened. iOS need not be running: the Files app shows the files when it looks.
 */
public final class SendActivity extends Activity {
    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Recreated (the manifest keeps it through rotation and resizing; this is for the rest):
        // the first instance's copy is still running, and the share is not taken twice.
        if (savedInstanceState != null) {
            finish();
            return;
        }
        if (Setup.needed(this)) {
            Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        Intent intent = getIntent();
        ArrayList<Uri> files = SharedFiles.files(intent);
        if (files.isEmpty()) {
            finish();
            return;
        }
        Device device = Device.current(this);
        // Admit before dispatch so a delayed copy cannot land on a restored volume.
        BackupAccess.Writer writer = device == Device.PHONE ? BackupAccess.phone.write() : null;
        if (device == Device.PHONE && writer == null) {
            done(getString(R.string.phone_backup_busy));
            return;
        }
        new Thread(() -> {
            try (BackupAccess.Writer held = writer) {
                File storage = IosFiles.localStorage(this, device);
                if (storage == null) {
                    done(getString(R.string.send_no_files_app));
                    return;
                }
                File dir = new File(storage, getString(R.string.send_folder));
                dir.mkdirs();
                IosFiles.shared(dir);
                int n = 0;
                for (Uri u : files) if (copy(u, dir)) n++;
                done(getResources().getQuantityString(R.plurals.send_files_done, n, n, files.size()));
            }
        }, "send").start();
    }

    private void done(String message) {
        runOnUiThread(() -> {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            finish();
        });
    }

    private boolean copy(Uri u, File dir) {
        String name = Installer.displayName(this, u);
        if (name == null || name.isEmpty()) name = u.getLastPathSegment();
        if (name == null || name.isEmpty()) name = "file";
        name = name.replace('/', '_');
        if (name.startsWith(".")) name = "_" + name;
        File f = new File(dir, name);
        for (int k = 2; f.exists(); k++) {
            int dot = name.lastIndexOf('.');
            f = new File(dir, (dot > 0 ? name.substring(0, dot) : name) + " (" + k + ")" + (dot > 0 ? name.substring(dot) : ""));
        }
        try (InputStream in = getContentResolver().openInputStream(u); OutputStream out = new FileOutputStream(f)) {
            if (in == null) throw new IOException("no stream");
            byte[] buf = new byte[1 << 16];
            for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
        } catch (IOException | SecurityException e) {
            f.delete();
            return false;
        }
        IosFiles.shared(f);
        return true;
    }
}
