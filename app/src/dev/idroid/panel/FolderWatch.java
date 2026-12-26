// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.os.FileObserver;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * One FileObserver for each folder, shared by everything in the process that watches it.
 *
 * Android keeps a single inotify watch for a path in a process: a FileObserver started on a
 * folder another one already watches takes over its events (and its event mask), and stopping
 * either stops both. The system's home is watched for home-ready, orientation-lock and
 * interface-orientation, and while a desktop window turns the old window and the new one watch
 * it at once; each goes through here instead, and sees every event in the folder.
 */
final class FolderWatch {
    /** Runs on FileObserver's thread for every event in the folder; `name` is the file's. */
    interface Listener {
        void onEvent(int event, String name);
    }

    private static final int MASK = FileObserver.CREATE | FileObserver.CLOSE_WRITE
            | FileObserver.MOVED_TO | FileObserver.DELETE;
    private static final Map<String, FolderWatch> WATCHES = new HashMap<>();

    private final FileObserver observer;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    @SuppressWarnings("deprecation")  // FileObserver(File, int) requires API 29
    private FolderWatch(String path) {
        observer = new FileObserver(path, MASK) {
            @Override
            public void onEvent(int event, String name) {
                for (Listener l : listeners) l.onEvent(event, name);
            }
        };
    }

    /** `listener` hears about `dir` from now until remove(). */
    static synchronized void add(File dir, Listener listener) {
        dir.mkdirs();
        String key = key(dir);
        FolderWatch w = WATCHES.get(key);
        if (w == null) {
            w = new FolderWatch(key);
            WATCHES.put(key, w);
            w.observer.startWatching();
        }
        w.listeners.addIfAbsent(listener);
    }

    static synchronized void remove(File dir, Listener listener) {
        String key = key(dir);
        FolderWatch w = WATCHES.get(key);
        if (w == null || !w.listeners.remove(listener) || !w.listeners.isEmpty()) return;
        WATCHES.remove(key);
        w.observer.stopWatching();
    }

    /** The same folder by any of its names (/data/user/0 is /data/data), as inotify sees it. */
    private static String key(File dir) {
        try {
            return dir.getCanonicalPath();
        } catch (IOException e) {
            return dir.getAbsolutePath();
        }
    }
}
