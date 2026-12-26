// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Preserve native seek, append and truncate on the descriptor Android gives an editor.
 * The parcel's close signal can arrive before a duplicate or detached fd closes. */
final class DocumentWriter implements Runnable {
    private static native boolean tryLock(int fd, boolean exclusive);

    // One retained admission, probe and retry per inode, even if an editor keeps
    // the file open across many saves through other descriptors.
    private static final Map<String, DocumentWriter> pending = new HashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable finished;
    private ParcelFileDescriptor probe;
    private String identity;
    private volatile boolean armed;

    private DocumentWriter(Runnable finished) { this.finished = finished; }

    static ParcelFileDescriptor open(File file, int mode, Runnable finished) throws IOException {
        DocumentWriter watch = new DocumentWriter(finished);
        // Even a truncating open must preserve the old contents if setup fails.
        ParcelFileDescriptor out = ParcelFileDescriptor.open(file,
                mode & ~ParcelFileDescriptor.MODE_TRUNCATE, watch.main, error -> {
                    if (watch.armed) watch.run();
                });
        try {
            System.loadLibrary("idroiddocument");
            StructStat stat = Os.fstat(out.getFileDescriptor());
            watch.identity = stat.st_dev + ":" + stat.st_ino;
            // Share the lock with other writers. An independent open, not dup(),
            // pins the same inode across renames without keeping the lock alive.
            synchronized (pending) {
                if (!tryLock(out.getFd(), false)) throw new IOException("Document is locked");
            }
            watch.probe = ParcelFileDescriptor.open(new File("/proc/self/fd/" + out.getFd()),
                    ParcelFileDescriptor.MODE_WRITE_ONLY);
            if ((mode & ParcelFileDescriptor.MODE_TRUNCATE) != 0)
                Os.ftruncate(out.getFileDescriptor(), 0);
            watch.armed = true;
            return out;
        } catch (ErrnoException | LinkageError e) {
            throw new IOException("Cannot monitor document writer", e);
        } finally {
            if (!watch.armed) {
                try { out.close(); }
                finally { if (watch.probe != null) watch.probe.close(); }
            }
        }
    }

    @Override public void run() {
        synchronized (pending) {
            DocumentWriter waiting = pending.get(identity);
            if (waiting == null || waiting == this) {
                if (!tryLock(probe.getFd(), true)) {
                    pending.put(identity, this);
                    main.postDelayed(this, 200);
                    return;
                }
                pending.remove(identity);
            }
            // Release our exclusive probe before admitting another shared open.
            // If another probe is waiting, its admission protects every duplicate
            // on this inode, and this individual save can retire immediately.
            try { probe.close(); } catch (IOException ignored) { }
        }
        finished.run();
    }
}
