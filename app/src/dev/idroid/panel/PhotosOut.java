// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * New photos, screenshots and videos of iOS in Android's gallery: iOS keeps what its camera and
 * screenshots make in /private/var/mobile/Media/DCIM (100APPLE and on), a directory of the app
 * here; a look every few seconds, for the life of the app's process, copies what is new there
 * into Android's Pictures/iOS and Movies/iOS (MediaStore, Android 10 and later). A file is taken
 * once its size has held for one look. What was there when this first ran for a device stays
 * in iOS. It follows the device the app is: a switch stops it, and the next start is the new
 * device's.
 */
final class PhotosOut {
    private static final String TAG = "iDroid";
    private static final long PERIOD_MS = 5000;
    private static PhotosOut instance;

    private final Context context;
    private final File home, dcim;
    private final SyncState state;  // "since" (the mark) and "done:PATH" = "SIZE TIME" past it
    private final Map<String, Long> sizes = new HashMap<>();  // last look's size of each newer file not yet copied
    /**
     * Each folder's modification time at its last listing: a folder no file was added to,
     * removed from or renamed into since, with no file of it still settling, is not listed
     * again (a library of thousands of photos was every file's stat each five seconds).
     */
    private final Map<String, Long> listed = new HashMap<>();
    private HandlerThread thread;
    private Handler handler;
    private long since;  // files modified after this (ms) are new

    private PhotosOut(Context c, File home) {
        context = c.getApplicationContext();
        this.home = home;
        dcim = new File(home, "root/private/var/mobile/Media/DCIM");
        // Kept in the device's root: another device, or firmware installed again, starts afresh.
        state = new SyncState(home, "photos-out");
        since = Long.parseLong(state.values.getProperty("since", "0"));
        if (since == 0) {  // the first run: what is there now is not new
            since = System.currentTimeMillis();
            state.values.setProperty("since", Long.toString(since));
            state.save();
        }
    }

    /** Copies the current device's new photos; a device switch since the last start moves it. */
    static synchronized void start(Context c) {
        if (android.os.Build.VERSION.SDK_INT < 29) return;
        File home = Kernel.home(c);
        if (instance != null && instance.home.equals(home)) return;
        stop();
        PhotosOut p = new PhotosOut(c, home);
        p.thread = new HandlerThread("photos-out");
        p.thread.start();
        p.handler = new Handler(p.thread.getLooper());
        p.handler.postDelayed(p::look, PERIOD_MS);
        instance = p;
    }

    /** Stops copying (a device switch: Kernel.switchTo; start begins again for the new one). */
    static synchronized void stop() {
        if (instance == null) return;
        instance.handler.removeCallbacksAndMessages(null);
        instance.thread.quitSafely();
        instance = null;
    }

    private static String version(File f) {
        return f.length() + " " + f.lastModified();
    }

    private void look() {
        try {
            File[] dirs = dcim.listFiles(File::isDirectory);
            // The mark moves to the newest file copied, but never past one still being written
            // or whose copy failed: those are looked at again. What is copied past the mark is
            // kept as done, so that it is not copied twice.
            long newest = since, waiting = Long.MAX_VALUE;
            boolean changed = false;
            if (dirs != null) {
                for (File d : dirs) {
                    long dirTime = d.lastModified();
                    Long listedAt = listed.get(d.getPath());
                    if (listedAt != null && listedAt == dirTime && !settling(d)) continue;
                    listed.put(d.getPath(), dirTime);
                    File[] files = d.listFiles(File::isFile);
                    if (files == null) continue;
                    for (File f : files) {
                        long m = f.lastModified();
                        if (m <= since || kind(f.getName()) == null) continue;
                        String doneKey = "done:" + f.getPath();
                        if (version(f).equals(state.values.getProperty(doneKey))) {
                            newest = Math.max(newest, m);
                            continue;
                        }
                        Long before = sizes.put(f.getPath(), f.length());
                        if (before == null || before != f.length() || f.length() == 0 || !export(f)) {
                            waiting = Math.min(waiting, m);
                            continue;
                        }
                        sizes.remove(f.getPath());
                        state.values.setProperty(doneKey, version(f));
                        changed = true;
                        newest = Math.max(newest, m);
                    }
                }
            }
            long mark = waiting == Long.MAX_VALUE ? newest : Math.max(since, Math.min(newest, waiting - 1));
            if (mark > since) {
                since = mark;
                state.values.setProperty("since", Long.toString(since));
                for (String k : state.values.stringPropertyNames()) {
                    if (!k.startsWith("done:")) continue;
                    String[] v = state.values.getProperty(k).split(" ");
                    if (v.length != 2 || Long.parseLong(v[1]) <= since) state.values.remove(k);
                }
                changed = true;
            }
            if (changed) state.save();
        } catch (RuntimeException e) {
            Log.w(TAG, "photos: look failed", e);
        }
        handler.postDelayed(this::look, PERIOD_MS);
    }

    /** Whether a file of folder `d` was still being written at the last look. */
    private boolean settling(File d) {
        String prefix = d.getPath() + File.separator;
        for (String path : sizes.keySet())
            if (path.startsWith(prefix)) return true;
        return false;
    }

    /** "image/png" and the like for a photo or video iOS makes; null for anything else. */
    private static String kind(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.startsWith(".")) return null;
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".heic")) return "image/heic";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".mp4")) return "video/mp4";
        return null;
    }

    private boolean export(File f) {
        String mime = kind(f.getName());
        boolean video = mime.startsWith("video/");
        ContentResolver cr = context.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, "iOS_" + f.getParentFile().getName() + "_" + f.getName());
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, video ? "Movies/iOS" : "Pictures/iOS");
        v.put(MediaStore.MediaColumns.DATE_TAKEN, f.lastModified());
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri collection = video ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                : MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri item = null;
        try {
            item = cr.insert(collection, v);
            if (item == null) throw new IOException("MediaStore refused " + f.getName());
            try (InputStream in = new FileInputStream(f); OutputStream out = cr.openOutputStream(item)) {
                if (out == null) throw new IOException("no stream for " + item);
                byte[] buf = new byte[1 << 16];
                for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
            }
            v.clear();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(item, v, null, null);
            Log.i(TAG, "photos: " + f.getName() + " to Android's gallery");
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "photos: cannot copy " + f, e);
            if (item != null) cr.delete(item, null, null);
            return false;
        }
    }
}
