// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Android's contacts, for iOS's Contacts: each contact added or changed since the last time
 * goes as a vCard (Android's own export of it) to /private/var/idroid/contacts-in in the
 * root, named by a hash of its lookup key; the contacts module of the host bridges' daemon
 * (guest/hostd/contacts.m) saves it, in place of what it made of it before. Runs as the app
 * shows, with the contacts permission (MainActivity asks for it), on a thread of its own.
 */
final class ContactsSync {
    private static final String TAG = "iDroid";
    private static boolean running;

    private ContactsSync() { }

    static boolean permitted(Context c) {
        return c.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED;
    }

    static synchronized void start(Context context) {
        if (running || !permitted(context)) return;
        running = true;
        Context c = context.getApplicationContext();
        File home = Kernel.home(c);  // the device now: a switch meanwhile does not move the sync
        new Thread(() -> {
            try {
                sync(c, home);
            } catch (RuntimeException e) {
                Log.w(TAG, "contacts: sync failed", e);
            } finally {
                synchronized (ContactsSync.class) {
                    running = false;
                }
            }
        }, "contacts").start();
    }

    private static void sync(Context c, File home) {
        SyncState state = new SyncState(home, "contacts");
        long since = Long.parseLong(state.values.getProperty("since", "0")), newest = since;
        long failedAt = Long.MAX_VALUE;  // the oldest change not sent: the mark stays before it
        File dir = new File(home, "root/private/var/idroid/contacts-in");
        ContentResolver cr = c.getContentResolver();
        int sent = 0;
        try (Cursor q = cr.query(ContactsContract.Contacts.CONTENT_URI,
                new String[] {ContactsContract.Contacts.LOOKUP_KEY, ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP},
                ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP + " > ?", new String[] {Long.toString(since)}, null)) {
            if (q == null) return;
            dir.mkdirs();
            while (q.moveToNext()) {
                String key = q.getString(0);
                long updated = q.getLong(1);
                if (key == null) continue;
                if (vcard(cr, key, dir)) {
                    sent++;
                    newest = Math.max(newest, updated);
                } else {
                    failedAt = Math.min(failedAt, updated);
                }
            }
        }
        // A failed export is tried again next time: the mark stops short of it (what was sent
        // after it is sent again then, replacing itself on iOS).
        long mark = failedAt == Long.MAX_VALUE ? newest : Math.min(newest, failedAt - 1);
        if (mark > since) {
            state.values.setProperty("since", Long.toString(mark));
            state.save();
        }
        if (sent > 0) Log.i(TAG, "contacts: " + sent + " to iOS");
    }

    private static boolean vcard(ContentResolver cr, String key, File dir) {
        String name = hash(key);
        File part = new File(dir, name + ".vcf.part"), f = new File(dir, name + ".vcf");
        Uri u = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_VCARD_URI, Uri.encode(key));
        try (InputStream in = cr.openInputStream(u); OutputStream out = new FileOutputStream(part)) {
            if (in == null) throw new IOException("no vCard");
            byte[] buf = new byte[1 << 14];
            for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
        } catch (IOException | RuntimeException e) {
            part.delete();
            return false;
        }
        return part.renameTo(f);
    }

    private static String hash(String key) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 12; i++) b.append(String.format("%02x", d[i]));
            return b.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(key.hashCode());
        }
    }
}
