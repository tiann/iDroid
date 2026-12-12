// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Locale;

/**
 * "Add to iOS Photos" in Android's share sheet, for photos and videos: each goes to
 * /private/var/idroid/photos-in in the root (written as NAME.part, renamed when whole), where
 * the photos module of the host bridges' daemon (guest/hostd/photos.m) adds it to iOS's photo
 * library and removes it. iOS need not be running: the module takes them as it starts.
 */
public final class PhotosInActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Setup.needed(this) || !Device.current(this).ios()) {
            Toast.makeText(this, R.string.photos_unavailable, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        Intent intent = getIntent();
        ArrayList<Uri> files = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) files.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> us = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (us != null) files.addAll(us);
        }
        if (files.isEmpty()) {
            finish();
            return;
        }
        File dir = new File(Kernel.home(this), "root/private/var/idroid/photos-in");
        Handler main = new Handler(Looper.getMainLooper());
        // Read while this activity lives: the permission to read the files is its.
        new Thread(() -> {
            dir.mkdirs();
            int done = 0;
            for (Uri u : files) if (copy(u, dir)) done++;
            int n = done;
            main.post(() -> {
                Toast.makeText(this, getResources().getQuantityString(R.plurals.photos_added, n, n, files.size()),
                        Toast.LENGTH_LONG).show();
                finish();
            });
        }, "photos-in").start();
    }

    private boolean copy(Uri u, File dir) {
        String type = getContentResolver().getType(u);
        String name = Installer.displayName(this, u);
        if (name == null || name.isEmpty()) name = u.getLastPathSegment();
        if (name == null || name.isEmpty()) name = "photo";
        name = name.replaceAll("[^A-Za-z0-9._ -]", "_");
        if (name.startsWith(".")) name = "_" + name;
        if (!name.contains(".") && type != null) name += "." + type.substring(type.indexOf('/') + 1).toLowerCase(Locale.ROOT);
        // A name of its own: two shares of IMG_0001.jpg are two photos.
        name = System.currentTimeMillis() + "-" + name;
        File part = new File(dir, name + ".part"), f = new File(dir, name);
        try (InputStream in = getContentResolver().openInputStream(u); OutputStream out = new FileOutputStream(part)) {
            if (in == null) throw new IOException("no stream");
            byte[] buf = new byte[1 << 16];
            for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
        } catch (IOException | SecurityException e) {
            part.delete();
            return false;
        }
        return part.renameTo(f);
    }
}
