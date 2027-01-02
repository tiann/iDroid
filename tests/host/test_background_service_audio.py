# SPDX-License-Identifier: GPL-3.0-or-later

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
BG_SERVICE = ROOT / "app/src/dev/idroid/panel/BackgroundService.java"

STUBS = {
    "android/app/ActivityManager.java": """
package android.app;
import android.content.Intent;
import java.util.Collections;
import java.util.List;
public class ActivityManager {
    public List<AppTask> getAppTasks() { return Collections.emptyList(); }
    public static class AppTask {
        public RecentTaskInfo getTaskInfo() { return new RecentTaskInfo(); }
    }
    public static class RecentTaskInfo {
        public Intent baseIntent;
    }
}
""",
    "android/app/Notification.java": """
package android.app;
import android.content.Context;
import android.graphics.drawable.Icon;
import android.media.session.MediaSession;
public class Notification {
    public static class Builder {
        public Builder(Context c, String ch) {}
        public Builder setSmallIcon(int id) { return this; }
        public Builder setContentTitle(CharSequence t) { return this; }
        public Builder setContentText(CharSequence t) { return this; }
        public Builder setContentIntent(PendingIntent p) { return this; }
        public Builder setOngoing(boolean o) { return this; }
        public Builder addAction(Action a) { return this; }
        public Builder setStyle(Style s) { return this; }
        public Notification build() { return new Notification(); }
    }
    public static class Action {
        public static class Builder {
            public Builder(Icon i, CharSequence t, PendingIntent p) {}
            public Action build() { return new Action(); }
        }
    }
    public static class Style {}
    public static class MediaStyle extends Style {
        public MediaStyle setMediaSession(MediaSession.Token t) { return this; }
        public MediaStyle setShowActionsInCompactView(int... idx) { return this; }
    }
}
""",
    "android/app/NotificationChannel.java": """
package android.app;
public class NotificationChannel {
    public NotificationChannel(String id, CharSequence name, int importance) {}
}
""",
    "android/app/NotificationManager.java": """
package android.app;
public class NotificationManager {
    public static final int IMPORTANCE_LOW = 2;
    public void createNotificationChannel(NotificationChannel c) {}
    public void notify(int id, Notification n) {}
}
""",
    "android/app/PendingIntent.java": """
package android.app;
import android.content.Context;
import android.content.Intent;
public class PendingIntent {
    public static final int FLAG_IMMUTABLE = 1;
    public static final int FLAG_UPDATE_CURRENT = 2;
    public static PendingIntent getActivity(Context c, int r, Intent i, int f) { return new PendingIntent(); }
    public static PendingIntent getService(Context c, int r, Intent i, int f) { return new PendingIntent(); }
}
""",
    "android/app/Service.java": """
package android.app;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
public abstract class Service extends Context {
    public static final int START_NOT_STICKY = 2;
    public void startForeground(int id, Notification n) {}
    public void startForeground(int id, Notification n, int type) {}
    public void stopSelf() {}
    public void stopSelf(int startId) {}
    protected void attachBaseContext(Context base) {}
    public void onDestroy() {}
    public void onTaskRemoved(Intent rootIntent) {}
    public int onStartCommand(Intent intent, int flags, int startId) { return START_NOT_STICKY; }
    public abstract IBinder onBind(Intent intent);
}
""",
    "android/content/ComponentName.java": """
package android.content;
public class ComponentName {
    private final String cls;
    public ComponentName(Context c, Class<?> cls) { this.cls = cls.getName(); }
    @Override public boolean equals(Object o) { return o instanceof ComponentName && cls.equals(((ComponentName) o).cls); }
    @Override public int hashCode() { return cls.hashCode(); }
}
""",
    "android/content/Context.java": """
package android.content;
import android.app.NotificationManager;
import java.io.File;
public class Context {
    public static final int MODE_PRIVATE = 0;
    public final SharedPreferences prefs = new SharedPreferences();
    public final NotificationManager nm = new NotificationManager();
    public Context getApplicationContext() { return this; }
    public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    public String getString(int id) { return ""; }
    public File getFilesDir() { return new File("."); }
    public ComponentName startForegroundService(Intent i) { return null; }
    @SuppressWarnings("unchecked")
    public <T> T getSystemService(Class<T> cls) {
        if (cls == NotificationManager.class) return (T) nm;
        return null;
    }
}
""",
    "android/content/Intent.java": """
package android.content;
public class Intent {
    public static final int FLAG_ACTIVITY_NEW_TASK = 1;
    public Intent() {}
    public Intent(Context c, Class<?> cls) {}
    public Intent addFlags(int f) { return this; }
    public Intent putExtra(String k, int v) { return this; }
    public int getIntExtra(String k, int def) { return def; }
    public ComponentName getComponent() { return null; }
}
""",
    "android/content/SharedPreferences.java": """
package android.content;
public class SharedPreferences {
    public boolean backgroundAudio = true;
    public boolean getBoolean(String k, boolean def) { return backgroundAudio; }
}
""",
    "android/content/pm/ServiceInfo.java": """
package android.content.pm;
public class ServiceInfo {
    public static final int FOREGROUND_SERVICE_TYPE_SPECIAL_USE = 1;
    public static final int FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK = 2;
}
""",
    "android/graphics/drawable/Icon.java": """
package android.graphics.drawable;
import android.content.Context;
public class Icon {
    public static Icon createWithResource(Context c, int id) { return new Icon(); }
}
""",
    "android/media/session/MediaSession.java": """
package android.media.session;
import android.content.Context;
import android.os.Handler;
public class MediaSession {
    public static class Token {}
    public static class Callback {
        public void onPlay() {}
        public void onPause() {}
        public void onSkipToNext() {}
        public void onSkipToPrevious() {}
    }
    public boolean released;
    public MediaSession(Context c, String tag) {}
    public void setCallback(Callback cb, Handler h) {}
    public void setActive(boolean active) {}
    public void setPlaybackState(PlaybackState state) {}
    public Token getSessionToken() { return new Token(); }
    public void release() { released = true; }
}
""",
    "android/media/session/PlaybackState.java": """
package android.media.session;
public class PlaybackState {
    public static final long ACTION_PLAY = 1;
    public static final long ACTION_PAUSE = 2;
    public static final long ACTION_PLAY_PAUSE = 4;
    public static final long ACTION_SKIP_TO_NEXT = 8;
    public static final long ACTION_SKIP_TO_PREVIOUS = 16;
    public static final int STATE_PLAYING = 3;
    public static final int STATE_PAUSED = 2;
    public static final long PLAYBACK_POSITION_UNKNOWN = -1;
    public static class Builder {
        public Builder setActions(long a) { return this; }
        public Builder setState(int s, long p, float sp) { return this; }
        public PlaybackState build() { return new PlaybackState(); }
    }
}
""",
    "android/os/Build.java": """
package android.os;
public class Build {
    public static final class VERSION {
        public static final int SDK_INT = 35;
    }
}
""",
    "android/os/Handler.java": """
package android.os;
import java.util.ArrayDeque;
import java.util.Queue;
public class Handler {
    public final Queue<Runnable> posted = new ArrayDeque<>();
    public int postDelayedCount;
    public Handler(Looper l) {}
    public boolean post(Runnable r) { posted.add(r); return true; }
    public boolean postDelayed(Runnable r, long delayMs) { postDelayedCount++; return true; }
    public void removeCallbacks(Runnable r) {}
    public void removeCallbacksAndMessages(Object token) { posted.clear(); }
    public void drain() {
        while (!posted.isEmpty()) posted.poll().run();
    }
}
""",
    "android/os/IBinder.java": """
package android.os;
public interface IBinder {}
""",
    "android/os/Looper.java": """
package android.os;
public class Looper {
    private static final Looper MAIN = new Looper();
    public static Looper getMainLooper() { return MAIN; }
}
""",
    "android/util/Log.java": """
package android.util;
public class Log {
    public static int w(String tag, String msg, Throwable t) { return 0; }
}
""",
    "android/R.java": """
package android;
public final class R {
    public static final class drawable {
        public static final int ic_media_previous = 1;
        public static final int ic_media_pause = 2;
        public static final int ic_media_play = 3;
        public static final int ic_media_next = 4;
    }
}
""",
    "dev/idroid/panel/R.java": """
package dev.idroid.panel;
public final class R {
    public static final class drawable { public static final int ic_launcher_monochrome = 1; }
    public static final class string {
        public static final int running_title = 1;
        public static final int running_channel = 2;
        public static final int running_text = 3;
        public static final int media_previous = 4;
        public static final int media_pause = 5;
        public static final int media_play = 6;
        public static final int media_next = 7;
    }
}
""",
    "dev/idroid/panel/AudioLink.java": """
package dev.idroid.panel;
final class AudioLink {
    interface Listener {
        void onPlaying();
        void onFocusLost();
    }
    Listener listener;
    int stopCalls;
    int reconnectCalls;
    boolean playing;
    void listen(Listener l) { this.listener = l; }
    void stop() { stopCalls++; }
    void reconnect() { reconnectCalls++; }
    boolean playing() { return playing; }
}
""",
    "dev/idroid/panel/Device.java": """
package dev.idroid.panel;
import android.content.Context;
import java.io.File;
enum Device {
    PHONE;
    static Device current(Context c) { return PHONE; }
    boolean ios() { return true; }
    CharSequence words(String s) { return s; }
    File home(Context c) { return c.getFilesDir(); }
}
""",
    "dev/idroid/panel/DownloadService.java": """
package dev.idroid.panel;
final class DownloadService { static boolean running() { return false; } }
""",
    "dev/idroid/panel/InstallJobs.java": """
package dev.idroid.panel;
import java.io.File;
final class InstallJobs {
    InstallJobs(File home) {}
    boolean guestBusy() { return false; }
}
""",
    "dev/idroid/panel/Installer.java": """
package dev.idroid.panel;
final class Installer { static boolean busy() { return false; } }
""",
    "dev/idroid/panel/Kernel.java": """
package dev.idroid.panel;
import android.content.Context;
final class Kernel {
    static Object stats;
    static int generation() { return 1; }
    static boolean panelAnswers(Context c) { return false; }
    static void restart(Context c) {}
}
""",
    "dev/idroid/panel/MainActivity.java": """
package dev.idroid.panel;
public class MainActivity {}
""",
    "dev/idroid/panel/AppLanguage.java": """
package dev.idroid.panel;
import android.content.Context;
final class AppLanguage {
    static Context wrap(Context base) { return base; }
}
""",
    "dev/idroid/panel/PanelLink.java": """
package dev.idroid.panel;
import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
final class PanelLink {
    static final int USAGE_PLAY = 1;
    static final int USAGE_PAUSE = 2;
    static final int USAGE_NEXT = 3;
    static final int USAGE_PREVIOUS = 4;
    static final AtomicInteger sentUsage = new AtomicInteger();
    static volatile CountDownLatch tapLatch;
    static File socketPath(Context c) { return new File("panel.sock"); }
    static void tap(File f, int usage) throws IOException {
        sentUsage.set(usage);
        CountDownLatch latch = tapLatch;
        if (latch != null) latch.countDown();
    }
}
""",
    "dev/idroid/panel/WatchActivity.java": """
package dev.idroid.panel;
public class WatchActivity {
    static boolean companion;
    public static class KeepAlive extends BackgroundService {}
}
""",
}

HARNESS = """
package dev.idroid.panel;

import android.os.Handler;
import java.lang.reflect.Field;

public class BackgroundServiceAudioHarness {
    public static void main(String[] args) throws Exception {
        BackgroundService service = new BackgroundService();
        Field runningField = BackgroundService.class.getDeclaredField("running");
        runningField.setAccessible(true);
        runningField.set(null, service);

        Field mainField = BackgroundService.class.getDeclaredField("main");
        mainField.setAccessible(true);
        Handler main = (Handler) mainField.get(service);

        AudioLink first = new AudioLink();
        AudioLink second = new AudioLink();

        // 1. Handing over first link attaches listener.
        if (!BackgroundService.keepAudio(first)) throw new AssertionError("expected keepAudio(first) true");
        AudioLink.Listener firstListener = first.listener;
        if (firstListener == null) throw new AssertionError("expected first listener attached");

        // 2. Handing over second link replaces first: detaches & stops first.
        if (!BackgroundService.keepAudio(second)) throw new AssertionError("expected keepAudio(second) true");
        if (first.listener != null) throw new AssertionError("expected first listener cleared on replacement");
        if (first.stopCalls != 1) throw new AssertionError("expected first.stop() called once, got " + first.stopCalls);
        if (second.stopCalls != 0) throw new AssertionError("unexpected second.stop()");

        // 3. Queued callbacks from the detached first link must not affect the active second link.
        int delayedBefore = main.postDelayedCount;
        PanelLink.sentUsage.set(0);
        java.util.concurrent.CountDownLatch staleLatch = new java.util.concurrent.CountDownLatch(1);
        PanelLink.tapLatch = staleLatch;
        firstListener.onPlaying();
        firstListener.onFocusLost();
        main.drain();
        if (staleLatch.await(150, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            throw new AssertionError("stale first.onFocusLost() sent media key for second link");
        }
        if (main.postDelayedCount != delayedBefore) {
            throw new AssertionError("stale first.onPlaying() mutated controls for second link");
        }
        if (PanelLink.sentUsage.get() != 0) {
            throw new AssertionError("stale first.onFocusLost() sent media key for second link");
        }

        // 4. Genuine focus loss on the active second link still pauses guest playback.
        java.util.concurrent.CountDownLatch activeLatch = new java.util.concurrent.CountDownLatch(1);
        PanelLink.tapLatch = activeLatch;
        second.listener.onFocusLost();
        main.drain();
        if (!activeLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
            throw new AssertionError("active second.onFocusLost() did not send media key");
        }
        if (PanelLink.sentUsage.get() != PanelLink.USAGE_PAUSE) {
            throw new AssertionError("expected USAGE_PAUSE, got " + PanelLink.sentUsage.get());
        }

        // 5. Re-handing the same link does not stop it.
        if (!BackgroundService.keepAudio(second)) throw new AssertionError("expected keepAudio(second) true");
        if (second.stopCalls != 0) throw new AssertionError("same link must not be stopped");

        // 6. onDestroy detaches listener before stopping held link.
        service.onDestroy();
        if (second.listener != null) throw new AssertionError("expected second listener cleared in onDestroy");
        if (second.stopCalls != 1) throw new AssertionError("expected second.stop() called once in onDestroy");
    }
}
"""


class BackgroundServiceAudioTest(unittest.TestCase):
    def test_keep_audio_replacement_and_stale_callbacks(self):
        javac = shutil.which("javac")
        java = shutil.which("java")
        self.assertIsNotNone(javac, "javac not found")
        self.assertIsNotNone(java, "java not found")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "src"
            classes = Path(tmp) / "classes"
            classes.mkdir()
            for rel, content in STUBS.items():
                path = src / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(content, encoding="utf-8")
            harness = src / "dev/idroid/panel/BackgroundServiceAudioHarness.java"
            harness.parent.mkdir(parents=True, exist_ok=True)
            harness.write_text(HARNESS, encoding="utf-8")
            sources = [str(p) for p in src.rglob("*.java")] + [str(BG_SERVICE)]
            compile_res = subprocess.run(
                [javac, "--release", "8", "-encoding", "UTF-8", "-Xlint:-options", "-nowarn",
                 "-d", str(classes), *sources],
                capture_output=True, text=True,
            )
            self.assertEqual(compile_res.returncode, 0, compile_res.stderr)
            run_res = subprocess.run(
                [java, "-cp", str(classes), "dev.idroid.panel.BackgroundServiceAudioHarness"],
                capture_output=True, text=True,
            )
            self.assertEqual(run_res.returncode, 0, run_res.stderr + run_res.stdout)


if __name__ == "__main__":
    unittest.main()
