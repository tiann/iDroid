# SPDX-License-Identifier: GPL-3.0-or-later
"""Compiles the app's AudioLink and BackgroundService against a small Android and runs a driver on them."""

from pathlib import Path
import subprocess
import tempfile

PANEL = Path(__file__).resolve().parents[2] / "app/src/dev/idroid/panel"
# How the panel's onStop hands its link over.
KEEP, = [s for s in (PANEL / "MainActivity.java").read_text(encoding="utf-8").splitlines() if "BackgroundService.keepAudio(" in s]
SOURCES = ("AudioLink", "AudioCatchUp", "AudioIdlePolicy", "BackgroundService", "BootWait")

BUILDER = "public static class Builder {\n%s\n}\n"


def chain(names):
    """Setters of a builder that ignore what they are given."""
    return "".join("public Builder %s(Object... o) { return this; }\n" % n for n in names.split())


def ints(names):
    return "".join("public static final int %s = %d;\n" % (n, i) for i, n in enumerate(names.split(), 1))


STUBS = {
    "android.content.SharedPreferences": """
        public final java.util.Map<String, Boolean> flags = new java.util.concurrent.ConcurrentHashMap<>();
        public boolean getBoolean(String k, boolean d) { return flags.getOrDefault(k, d); }""",
    "android.content.Context": """
        public static final int MODE_PRIVATE = 0, RECEIVER_NOT_EXPORTED = 4;
        public static final String AUDIO_SERVICE = "audio";
        public static final SharedPreferences prefs = new SharedPreferences();
        public static final android.media.AudioManager audio = new android.media.AudioManager();
        public static final java.util.Map<BroadcastReceiver, IntentFilter> receivers =
                new java.util.concurrent.ConcurrentHashMap<>();
        public Context getApplicationContext() { return this; }
        public SharedPreferences getSharedPreferences(String n, int mode) { return prefs; }
        public Object getSystemService(String n) { return audio; }
        @SuppressWarnings("unchecked") public <T> T getSystemService(Class<T> c) {
            try { return c == android.media.AudioManager.class ? (T) audio : c.getConstructor().newInstance(); }
            catch (ReflectiveOperationException e) { return null; }
        }
        public String getString(int id) { return "text"; }
        public java.io.File getFilesDir() { return new java.io.File("files"); }
        public void startForegroundService(Intent i) { }
        public Intent registerReceiver(BroadcastReceiver r, IntentFilter f) { receivers.put(r, f); return null; }
        public Intent registerReceiver(BroadcastReceiver r, IntentFilter f, int flags) { return registerReceiver(r, f); }
        public void unregisterReceiver(BroadcastReceiver r) {
            if (receivers.remove(r) == null) throw new IllegalArgumentException("not registered");
        }
        /** Android's broadcast, on the main thread. */
        public void broadcast(String action) {
            new android.os.Handler(null).post(() -> receivers.forEach((r, f) -> {
                if (f.action.equals(action)) r.onReceive(this, new Intent(action));
            }));
        }""",
    "android.content.BroadcastReceiver": "public abstract void onReceive(Context c, Intent i);",
    "android.content.IntentFilter": """
        final String action;
        public IntentFilter(String a) { action = a; }""",
    "android.content.Intent": """
        public static final int FLAG_ACTIVITY_NEW_TASK = 1;
        private final String action;
        public Intent(String a) { action = a; }
        public Intent(Context c, Class<?> k) { action = null; }
        public String getAction() { return action; }
        public Intent putExtra(String k, int v) { return this; }
        public int getIntExtra(String k, int d) { return d; }
        public Intent addFlags(int f) { return this; }
        public ComponentName getComponent() { return null; }""",
    "android.content.ComponentName": "public ComponentName(Context c, Class<?> k) { }",
    "android.content.pm.ServiceInfo": ints("FOREGROUND_SERVICE_TYPE_SPECIAL_USE FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK"),
    "android.graphics.drawable.Icon":
        "public static Icon createWithResource(android.content.Context c, int id) { return new Icon(); }",
    "android.R": "public static class drawable { %s }" % ints("ic_media_previous ic_media_pause ic_media_play ic_media_next"),
    "android.app.Service": """
        public static final int START_NOT_STICKY = 2;
        protected void attachBaseContext(android.content.Context c) { }
        public int onStartCommand(android.content.Intent i, int f, int id) { return 0; }
        public void onTaskRemoved(android.content.Intent i) { }
        public void onDestroy() { }
        public android.os.IBinder onBind(android.content.Intent i) { return null; }
        public void stopSelf() { }
        public void stopSelf(int id) { }
        public void startForeground(int id, Notification n) { }
        public void startForeground(int id, Notification n, int type) { }""",
    "android.app.ActivityManager": """
        public static class RecentTaskInfo { public android.content.Intent baseIntent; }
        public static class AppTask { public RecentTaskInfo getTaskInfo() { return null; } }
        public java.util.List<AppTask> getAppTasks() { return new java.util.ArrayList<>(); }""",
    "android.app.PendingIntent": ints("FLAG_IMMUTABLE") + """
        public static PendingIntent getService(Object... o) { return null; }
        public static PendingIntent getActivity(Object... o) { return null; }""",
    "android.app.NotificationChannel": "public NotificationChannel(String a, String b, int c) { }",
    "android.app.NotificationManager": ints("IMPORTANCE_LOW") + """
        public void createNotificationChannel(NotificationChannel c) { }
        public void notify(int id, Notification n) { }""",
    "android.app.Notification": """
        public static class Action {
            public static class Builder {
                public Builder(Object... o) { }
                public Action build() { return null; }
            }
        }
        public static class MediaStyle {
            public MediaStyle setMediaSession(Object o) { return this; }
            public MediaStyle setShowActionsInCompactView(int... i) { return this; }
        }""" + BUILDER % ("public Builder(Object... o) { }\npublic Notification build() { return new Notification(); }\n"
                          + chain("setSmallIcon setContentTitle setContentText setContentIntent setOngoing addAction setStyle")),
    "android.media.session.MediaSession": """
        public static class Callback {
            public void onPlay() { }
            public void onPause() { }
            public void onSkipToNext() { }
            public void onSkipToPrevious() { }
        }
        public MediaSession(Object c, String n) { }
        public void setCallback(Callback c, android.os.Handler h) { }
        public void setActive(boolean on) { }
        public void setPlaybackState(PlaybackState s) { }
        public Object getSessionToken() { return null; }
        public void release() { }""",
    "android.media.session.PlaybackState": ints(
        "ACTION_PLAY ACTION_PAUSE ACTION_PLAY_PAUSE ACTION_SKIP_TO_NEXT ACTION_SKIP_TO_PREVIOUS STATE_PLAYING"
        " STATE_PAUSED PLAYBACK_POSITION_UNKNOWN")
        + BUILDER % ("public PlaybackState build() { return null; }\n" + chain("setActions setState")),
    "android.os.IBinder": "",
    "android.os.Looper": "public static Looper getMainLooper() { return null; }",
    # Every handler here is the main thread's.
    "android.os.Handler": """
        private static final java.util.concurrent.ScheduledExecutorService main =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        private final java.util.Map<Runnable, java.util.concurrent.Future<?>> posted = new java.util.HashMap<>();
        public Handler(Looper l) { }
        public boolean post(Runnable r) { return postDelayed(r, 0); }
        public synchronized boolean postDelayed(Runnable r, long ms) {
            posted.put(r, main.schedule(r, ms, java.util.concurrent.TimeUnit.MILLISECONDS));
            return true;
        }
        public synchronized void removeCallbacks(Runnable r) {
            java.util.concurrent.Future<?> f = posted.remove(r);
            if (f != null) f.cancel(false);
        }
        public synchronized void removeCallbacksAndMessages(Object token) {
            for (java.util.concurrent.Future<?> f : posted.values()) f.cancel(false);
        }""",
    "android.os.Build": "public static class VERSION { public static final int SDK_INT = 34; }",
    "android.os.Process": ints("THREAD_PRIORITY_URGENT_AUDIO THREAD_PRIORITY_AUDIO")
        + "public static void setThreadPriority(int p) { }",
    "android.os.SystemClock": """
        public static long uptimeMillis() { return System.nanoTime() / 1000000; }
        public static long elapsedRealtime() { return uptimeMillis(); }""",
    "android.util.Log": "".join("public static int %s(String t, String m) { return 0; }\n"
                                "public static int %s(String t, String m, Throwable e) { return 0; }\n" % (l, l)
                                for l in "diw"),
    "android.media.AudioDeviceInfo": "public int getId() { return 1; }",
    "android.media.AudioAttributes": ints("USAGE_MEDIA CONTENT_TYPE_MUSIC")
        + BUILDER % ("public AudioAttributes build() { return null; }\n" + chain("setUsage setContentType")),
    "android.media.AudioFormat": ints("ENCODING_PCM_16BIT ENCODING_PCM_FLOAT CHANNEL_OUT_MONO CHANNEL_OUT_STEREO")
        + BUILDER % ("public AudioFormat build() { return null; }\n" + chain("setSampleRate setChannelMask setEncoding")),
    "android.media.AudioTimestamp": "public long framePosition, nanoTime;",
    "android.media.AudioFocusRequest": """
        public AudioManager.OnAudioFocusChangeListener listener;
        public static class Builder {
            private final AudioFocusRequest made = new AudioFocusRequest();
            public Builder(int gain) { }
            public Builder setAudioAttributes(AudioAttributes a) { return this; }
            public Builder setOnAudioFocusChangeListener(AudioManager.OnAudioFocusChangeListener l) {
                made.listener = l;
                return this;
            }
            public Builder setWillPauseWhenDucked(boolean b) { return this; }
            public Builder setAcceptsDelayedFocusGain(boolean b) { return this; }
            public AudioFocusRequest build() { return made; }
        }""",
    # Whoever asks last has the focus, as between two media apps.
    "android.media.AudioManager": """
        public interface OnAudioFocusChangeListener { void onAudioFocusChange(int change); }
        public static final String ACTION_AUDIO_BECOMING_NOISY = "android.media.AUDIO_BECOMING_NOISY";
        public static final int AUDIOFOCUS_GAIN = 1, AUDIOFOCUS_LOSS = -1, AUDIOFOCUS_LOSS_TRANSIENT = -2,
                AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK = -3, AUDIOFOCUS_REQUEST_FAILED = 0,
                AUDIOFOCUS_REQUEST_GRANTED = 1, AUDIOFOCUS_REQUEST_DELAYED = 2;
        public volatile AudioFocusRequest owner;
        public volatile int requests;
        public synchronized int requestAudioFocus(AudioFocusRequest r) {
            owner = r;
            ++requests;
            return AUDIOFOCUS_REQUEST_GRANTED;
        }
        public synchronized int abandonAudioFocusRequest(AudioFocusRequest r) {
            if (owner == r) owner = null;
            return 1;
        }
        /** Another app starts to play. */
        public synchronized void takenByAnother() {
            AudioFocusRequest was = owner;
            owner = null;
            if (was != null)
                new android.os.Handler(null).post(() -> was.listener.onAudioFocusChange(AUDIOFOCUS_LOSS));
        }""",
    # Plays in real time what it was given, and stands still without.
    "android.media.AudioTrack": """
        public static final int SUCCESS = 0, ERROR = -1, ERROR_BAD_VALUE = -2, ERROR_INVALID_OPERATION = -3,
                ERROR_DEAD_OBJECT = -6, MODE_STREAM = 1, PERFORMANCE_MODE_LOW_LATENCY = 1, WRITE_BLOCKING = 0;
        private static final int RATE = 48000, FRAME = 8;
        public static volatile AudioTrack last;
        public volatile float volume = 1;
        public volatile boolean on;
        private int bytes;
        private double head;
        private long written, at;
        public static class Builder {
            private final AudioTrack made = new AudioTrack();
            public Builder setAudioAttributes(AudioAttributes a) { return this; }
            public Builder setAudioFormat(AudioFormat f) { return this; }
            public Builder setBufferSizeInBytes(int n) { made.bytes = n; return this; }
            public Builder setTransferMode(int m) { return this; }
            public Builder setPerformanceMode(int m) { return this; }
            public AudioTrack build() { return last = made; }
        }
        public static int getMinBufferSize(int rate, int mask, int encoding) { return RATE / 25 * FRAME; }
        private void advance() {
            long now = System.nanoTime();
            if (on) head = Math.min(written, head + (now - at) * (double) RATE / 1e9);
            at = now;
        }
        public synchronized int write(java.nio.ByteBuffer b, int n, int mode) {
            advance();
            while (on && (written - head) * FRAME + n > bytes) {
                try { wait(1); } catch (InterruptedException e) { return ERROR; }
                advance();
            }
            b.position(b.position() + n);
            written += n / FRAME;
            return n;
        }
        public synchronized int getPlaybackHeadPosition() { advance(); return (int) head; }
        public synchronized void play() { advance(); on = true; }
        public synchronized void stop() { on = false; head = written = 0; }
        public void release() { on = false; }
        public int setVolume(float v) { volume = v; return SUCCESS; }
        public int getBufferSizeInFrames() { return bytes / FRAME; }
        public int setStartThresholdInFrames(int n) { return n; }
        public int setPlaybackRate(int r) { return ERROR_INVALID_OPERATION; }
        public boolean getTimestamp(AudioTimestamp t) { return false; }
        public AudioDeviceInfo getPreferredDevice() { return null; }
        public boolean setPreferredDevice(AudioDeviceInfo d) { return true; }""",
    "dev.idroid.panel.HostSocket": """
        /** What ikernel's end writes. */
        static final class Guest extends java.io.InputStream {
            private final java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream();
            private int at, timeout;
            private boolean closed;
            synchronized void send(byte[] b) { if (!closed) data.write(b, 0, b.length); notifyAll(); }
            @Override public synchronized int available() { return data.size() - at; }
            @Override public int read() { throw new AssertionError(); }
            @Override public synchronized int read(byte[] b, int off, int len) throws java.io.IOException {
                long end = System.nanoTime() + timeout * 1000000L;
                while (available() == 0) {
                    if (closed) return -1;
                    long left = timeout == 0 ? 1000 : (end - System.nanoTime()) / 1000000;
                    if (left <= 0) throw new java.net.SocketTimeoutException();
                    try { wait(left); } catch (InterruptedException e) { throw new java.io.InterruptedIOException(); }
                }
                int n = Math.min(len, available());
                System.arraycopy(data.toByteArray(), at, b, off, n);
                at += n;
                if (at == data.size()) { data.reset(); at = 0; }
                return n;
            }
            @Override public synchronized void close() { closed = true; notifyAll(); }
        }
        static volatile Guest guest;
        private final Guest in = new Guest();
        static HostSocket connect(java.io.File path) {
            HostSocket s = new HostSocket();
            s.in.send(java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putInt(0x55414449).putInt(48000).putInt(2).putInt(32).array());
            guest = s.in;
            return s;
        }
        java.io.InputStream getInputStream() { return in; }
        void setSoTimeout(int ms) { synchronized (in) { in.timeout = ms; } }
        public void close() throws java.io.IOException { in.close(); }""",
    "dev.idroid.panel.PanelLink": """
        static final int USAGE_PLAY = 0xB0, USAGE_PAUSE = 0xB1, USAGE_NEXT = 0xB5, USAGE_PREVIOUS = 0xB6;
        /** The keys iOS got. */
        static final java.util.List<Integer> keys = new java.util.concurrent.CopyOnWriteArrayList<>();
        static java.io.File socketPath(android.content.Context c) { return new java.io.File("panel.sock"); }
        static void tap(java.io.File panel, int usage) throws java.io.IOException { keys.add(usage); }""",
    "dev.idroid.panel.Device": """
        static final Device PHONE = new Device();
        static Device current(android.content.Context c) { return PHONE; }
        static volatile boolean ios = true;
        boolean ios() { return ios; }
        java.io.File home(android.content.Context c) { return new java.io.File("home"); }
        CharSequence words(CharSequence s) { return s; }""",
    "dev.idroid.panel.Kernel": """
        static Object stats;
        static java.io.File home(android.content.Context c) { return new java.io.File("home"); }
        static int generation() { return 1; }
        static boolean panelAnswers(android.content.Context c) { return true; }
        static void restart(android.content.Context c) { }""",
    "dev.idroid.panel.GamepadAudio":
        "static android.media.AudioDeviceInfo headset(android.content.Context c) { return null; }",
    "dev.idroid.panel.MainActivity": """
        static final String AUDIO_EFFECTS = "audio-effects";
        private final Object self = this, visible = this;
        private final AudioLink sound;
        MainActivity(AudioLink link) { sound = link; }
        boolean isChangingConfigurations() { return false; }
        void onStop() {
            %s
        }""" % KEEP,
    "dev.idroid.panel.WatchActivity": "static boolean companion;\nstatic class KeepAlive { }",
    "dev.idroid.panel.AppLanguage":
        "static android.content.Context wrap(android.content.Context c) { return c; }",
    "dev.idroid.panel.DownloadService": "static boolean running() { return false; }",
    "dev.idroid.panel.Installer": "static boolean busy() { return false; }",
    "dev.idroid.panel.InstallJobs": "InstallJobs(java.io.File f) { }\nboolean guestBusy() { return false; }",
    "dev.idroid.panel.R": "static class drawable { %s }\nstatic class string { %s }" % (
        ints("ic_launcher_monochrome"),
        ints("running_title running_text running_channel media_previous media_pause media_play media_next")),
    "dev.idroid.panel.Fixture": """
        static final android.content.Context app = new android.content.Context();
        private static volatile boolean sounding;
        /** What iOS sends, as the iPhone's float: a sound, or silence as for a while after a pause. */
        static volatile float sample = 0.1f;

        static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }
        static boolean until(java.util.function.BooleanSupplier done, int ms) throws InterruptedException {
            for (long end = System.nanoTime() + ms * 1000000L; System.nanoTime() < end; Thread.sleep(2))
                if (done.getAsBoolean()) return true;
            return done.getAsBoolean();
        }
        static void onMain(Runnable r) throws Exception {
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            new android.os.Handler(null).post(() -> { r.run(); done.countDown(); });
            check(done.await(5, java.util.concurrent.TimeUnit.SECONDS), "the main thread is stuck");
        }
        /** iOS's sound, an IO cycle at a time, until silence(). A game's goes on like this. */
        static void sound() {
            sounding = true;
            Thread t = new Thread(() -> {
                long start = System.nanoTime();
                for (long n = 0; sounding; ++n) {
                    HostSocket.Guest g = HostSocket.guest;
                    java.nio.ByteBuffer cycle = java.nio.ByteBuffer.allocate(1024 * 8)
                            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    while (cycle.hasRemaining()) cycle.putFloat(sample);
                    if (g != null) g.send(cycle.array());
                    long left = start + (n + 1) * 1024 * 1000000000L / 48000 - System.nanoTime();
                    if (left > 0) java.util.concurrent.locks.LockSupport.parkNanos(left);
                }
            });
            t.setDaemon(true);
            t.start();
        }
        static void silence() { sounding = false; }
        static boolean heard() {
            android.media.AudioTrack t = android.media.AudioTrack.last;
            return t != null && t.on && t.volume == 1;
        }
        /** The panel goes from the screen (main thread). */
        static void leave(AudioLink link) { new MainActivity(link).onStop(); }
        /** Its activity is made again, as for a new theme, in one go on the main thread. */
        static void recreate(AudioLink link) throws Exception {
            onMain(() -> {
                new MainActivity(link) {
                    @Override boolean isChangingConfigurations() { return true; }
                }.onStop();
                check(BackgroundService.takeAudio() == link, "the link is gone");
            });
        }
        /** A system runs, with Settings > background sound on or off. */
        static void service(boolean background) {
            app.getSharedPreferences("panel", 0).flags.put(BackgroundService.BACKGROUND_AUDIO, background);
            BackgroundService.start(app);
            new BackgroundService().onStartCommand(null, 0, 1);
        }""",
}

DECLARATIONS = {
    "android.content.BroadcastReceiver": "public abstract class BroadcastReceiver",
    "android.app.Service": "public class Service extends android.content.Context",
    "android.os.IBinder": "public interface IBinder",
    "dev.idroid.panel.HostSocket": "final class HostSocket implements java.io.Closeable",
    "dev.idroid.panel.MainActivity": "class MainActivity extends android.content.Context",
}


def run(test, body):
    """Runs `body`, the main() of a class beside AudioLink; its failed checks fail `test`."""
    with tempfile.TemporaryDirectory() as tmp:
        files = []
        for name, text in STUBS.items():
            package, cls = name.rsplit(".", 1)
            path = Path(tmp, "src", *package.split("."), cls + ".java")
            path.parent.mkdir(parents=True, exist_ok=True)
            head = DECLARATIONS.get(name, "public class " + cls)
            path.write_text("package %s;\n%s {\n%s\n}\n" % (package, head, text), encoding="utf-8")
            files.append(path)
        path = Path(tmp, "src/dev/idroid/panel/Driver.java")
        path.write_text("package dev.idroid.panel;\nclass Driver extends Fixture {\n"
                        "public static void main(String[] args) {\ntry {\n" + body
                        + "\nSystem.exit(0);\n} catch (Throwable e) {\ne.printStackTrace();\nSystem.exit(1);\n}\n}\n}\n", encoding="utf-8")
        files += [path, *(PANEL / (s + ".java") for s in SOURCES)]
        out = Path(tmp, "out")
        built = subprocess.run(["javac", "-nowarn", "-encoding", "UTF-8", "-d", out, *files],
                               capture_output=True, text=True)
        test.assertEqual(built.returncode, 0, built.stderr)
        ran = subprocess.run(["java", "-cp", out, "dev.idroid.panel.Driver"],
                             capture_output=True, text=True, timeout=60)
        test.assertEqual(ran.returncode, 0, ran.stdout + ran.stderr)
