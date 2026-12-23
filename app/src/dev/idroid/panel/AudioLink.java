// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.util.Log;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The client end of ikernel's audio link (kernel/hostlink.h): what the phone's speaker
 * plays, played on this device. The link is up once the phone's audio server is, and sends
 * samples only while something plays there. Reconnects for as long as it runs.
 *
 * The AudioTrack is stopped while silent so AudioFlinger does not starve
 * and accumulate idle underruns, uses low-latency mode with a compact jitter buffer, and
 * publishes its live output latency so HapticLink can align concurrent haptics with the
 * acoustic output.
 */
final class AudioLink {
    private static final String TAG = "iDroidAudio";
    private static final int FORMAT = 0x55414449;  // 'IDAU'
    /** Silence after the last received PCM chunk before stopping the track to avoid underruns. */
    private static final int IDLE_MS = 50;
    /** Target jitter cushion ahead of the playback head: absorbs a 21.3 ms guest IO cycle. */
    private static final int TARGET_MS = 25;
    /** Requested track capacity, subject to Android's minimum. */
    private static final int BUFFER_MS = 60;
    /** Discard oldest queued stream frames if total lag exceeds this threshold. */
    private static final int MAX_LAG_MS = 120;
    /** Upper bound on reported audio-to-haptic sync delay. */
    private static final int MAX_SYNC_MS = 250;
    /** Conservative initial HAL output latency estimate until AudioTrack.getTimestamp locks in. */
    private static final int DEFAULT_HAL_MS = 25;
    /** Retry cadence for a denied/delayed focus request that got no callback. */
    private static final long FOCUS_RETRY_MS = 1000;

    /** Told on the link's own threads; BackgroundService listens while it holds the link. */
    interface Listener {
        /** Sound began or ended (playing()). */
        void onPlaying();
        /** Another app took the audio focus for good: what iOS still plays is not heard. */
        void onFocusLost();
    }

    private volatile Listener listener;
    private volatile boolean background;
    private volatile boolean running = true;
    private PowerManager.WakeLock wakeLock;
    private boolean wakeHeld;
    private boolean started;
    private File path;
    private volatile HostSocket socket;
    private Thread thread;
    private android.content.Context app;
    private volatile int latencyMs;

    // The guest's speaker stream is a media playback like any other: it must join Android's
    // audio focus arbitration, otherwise guest sound and Android sound play over each other
    // (an incoming call, navigation or a local music app is not warned and cannot duck us).
    // Focus lives on this link for its whole life and is applied as a per-track gain only —
    // never by touching STREAM_MUSIC, which VolumeLink owns and keeps in sync with the guest.
    private android.media.AudioManager audioManager;
    // One request per playback burst. Android delivers OnAudioFocusChange on its main
    // looper, so a LOSS queued for burst A can otherwise run after the worker has drained A
    // and obtained focus for B. Each request carries its own generation and listener;
    // abandoning a burst retires that generation, and late callbacks are ignored.
    private static final class FocusClaim {
        final android.media.AudioFocusRequest request;
        final int generation;
        boolean abandoned;  // guarded by the owning AudioLink
        FocusClaim(android.media.AudioFocusRequest request, int generation) {
            this.request = request;
            this.generation = generation;
        }
    }
    private FocusClaim focus;       // current burst's request, guarded by this
    private int focusGeneration;    // monotonic, guarded by this
    // Start silent. Raise the gain only once focus is actually granted: a denied,
    // delayed or failed request must never let guest audio play over a live call.
    private volatile float focusGain = 0f;
    private float appliedGain = -1f;
    // Focus state is owned by the audio worker and guarded by this link, so a stop()
    // racing an in-flight request cannot leave a stopped activity holding focus.
    private boolean focusGranted;   // grant received, currently owns focus
    private boolean focusPending;   // DELAYED request awaiting a GAIN callback
    private volatile boolean focusLostForBurst;  // permanent loss: no retry until the next burst
    private volatile boolean trackWantsFocus;  // a playback burst (or its silence hold) is active and needs focus
    private volatile boolean realPlaying;      // real non-silence guest audio is playing (drives media controls)
    private long nextFocusRetryMs;  // retry deadline for an outright FAILED request

    // Yield to EVERY Android-side sound owner, never play over it:
    //  - an incoming phone call (VOICE_COMMUNICATION) -> LOSS_TRANSIENT, mute at once, so the
    //    guest's music/ring/voice is never heard on top of the person talking;
    //  - the device ringtone / alarm / any other app's audio -> LOSS(_TRANSIENT), mute too;
    //  - navigation or a voice assistant -> CAN_DUCK, drop to a low level so the prompt wins;
    //  - the user listening to music on Android while the guest is idle -> we never claim
    //    focus at all (see requestFocus: only on the first PCM burst), so we cannot steal it.
    // In every mute case the socket keeps draining: stopping the reader would block the
    // guest's audio server and stall its own side of the call/music, which is worse.
    private void onFocusChange(int generation, int change) {
        synchronized (this) {
            // A callback queued for a drained/abandoned burst must not mutate the current
            // one. focus is cleared on abandon, and its generation is checked as well.
            FocusClaim claim = focus;
            if (claim == null || claim.abandoned || claim.generation != generation) {
                Log.i(TAG, "audio focus change=" + change + " ignored (retired generation=" + generation + ")");
                return;
            }
            switch (change) {
                case android.media.AudioManager.AUDIOFOCUS_GAIN:
                    // A delayed grant can arrive after stop() or after the burst drained.
                    // Never keep focus for playback that no longer wants it: release it.
                    if (!running || !trackWantsFocus) {
                        abandonFocus();
                        break;
                    }
                    // (Re)gained, possibly after a delayed request: restore full level.
                    focusGranted = true;
                    focusPending = false;
                    focusLostForBurst = false;
                    focusGain = 1f;
                    break;
                case android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                    // Navigation / notification may be delivered to a request that is still
                    // DELAYED and has never owned focus. It must stay silent until GAIN.
                    focusGain = focusGranted ? 0.25f : 0f;
                    break;
                case android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                    // Call / ringtone: silence now; Android restores focus when it ends.
                    focusGain = 0f;
                    break;
                case android.media.AudioManager.AUDIOFOCUS_LOSS:
                    // Permanent loss is NOT auto-restored. Unregister the request so a late
                    // GAIN cannot resurrect it, stay muted for the rest of the burst, and
                    // re-request only when a new burst starts.
                    focusLostForBurst = true;
                    releaseClaimLocked();
                    Listener l = listener;
                    if (l != null) l.onFocusLost();
                    break;
            }
            Log.i(TAG, "audio focus change=" + change + " gain=" + focusGain
                    + " granted=" + focusGranted + " generation=" + generation);
        }
    }

    /**
     * Current end-to-end speaker output latency in milliseconds while audio is actively playing,
     * or 0 while silent. Used by HapticLink to keep concurrent haptics aligned with sound.
     */
    int outputLatencyMs() {
        return latencyMs;
    }

    /** `l` is also told of a focus this burst had lost before. */
    synchronized void listen(Listener l) {
        listener = l;
        if (l != null && trackWantsFocus && focusLostForBurst) l.onFocusLost();
    }

    /** Switches between foreground and background buffering profiles and wake-lock policy. */
    void setBackground(boolean background) {
        this.background = background;
    }

    /** Whether iOS is playing real audio that this device lets be heard. */
    boolean playing() {
        return realPlaying && !focusLostForBurst;
    }

    private void setRealPlaying(boolean on) {
        if (realPlaying == on) return;
        realPlaying = on;
        Listener l = listener;
        if (l != null) l.onPlaying();
    }

    private void setPlaying(boolean on) {
        if (on) focusLostForBurst = false;  // a loss was the last burst's
        trackWantsFocus = on;
        setRealPlaying(on);
    }

    /** Connects again, with a track made for the settings as they are now. */
    void reconnect() {
        HostSocket s;
        synchronized (this) { s = socket; }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private AudioDeviceInfo headset;
    private AudioTrack active;

    // Both input and audio device callbacks can be first on plug or unplug.
    // Hold the same lock when detaching a track, so callbacks never race release().
    void devicesChanged(Context context) {
        if (!running) return;
        AudioDeviceInfo device = GamepadAudio.headset(context);
        synchronized (this) {
            if (!running) return;
            headset = device;
            if (active != null) route();
        }
    }

    private void route() {
        AudioDeviceInfo previous = active.getPreferredDevice();
        if (previous != null) {
            if (headset != null && previous.getId() == headset.getId()) return;
            if (!prefer(null)) {
                // A stale preference that cannot be cleared must not survive
                // unplug. Reconnect with a fresh track, as for a failed write.
                try { socket.close(); } catch (IOException ignored) { }
                return;
            }
        }
        // A disappearing or unsupported sink can reject the request. Leave the
        // default in effect in that case. Never change Android's global route.
        if (headset != null) prefer(headset);
    }

    private boolean prefer(AudioDeviceInfo device) {
        try {
            return active.setPreferredDevice(device);
        } catch (SecurityException | IllegalArgumentException | IllegalStateException | UnsupportedOperationException e) {
            return false;
        }
    }

    /** Whether the user opted in to system audio effects (normal mixer) for guest audio. */
    private boolean systemAudioEffects() {
        return app != null && Device.current(app) == Device.PHONE
                && app.getSharedPreferences("panel", 0)
                .getBoolean(MainActivity.AUDIO_EFFECTS, false);
    }

    /** The socket a system serves the speaker on, beside the device's root (--audio-socket). */
    static File socketPath(android.content.Context c) {
        return new File(Kernel.home(c), "audio.sock");
    }

    synchronized void start(android.content.Context app, File path) {
        if (!running || started || path == null) return;
        this.app = app == null ? null : app.getApplicationContext();
        this.path = path;
        if (this.app != null) {
            audioManager = (android.media.AudioManager) this.app.getSystemService(android.content.Context.AUDIO_SERVICE);
        }
        if (audioManager == null) {
            // No focus source (e.g. a null-context test): play normally, no arbitration.
            focusGain = 1f;
        }
        started = true;
        thread = new Thread(this::run, "audio-link");
        thread.start();
    }

    /** A fresh request and listener for this burst; the generation is captured in the callback. */
    private android.media.AudioFocusRequest buildFocusRequest(int generation) {
        android.media.AudioAttributes attrs = new android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        return new android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(change -> onFocusChange(generation, change))
                // Duck ourselves via the track's gain, not by letting the system
                // change STREAM_MUSIC (that would fight VolumeLink's two-way sync).
                .setWillPauseWhenDucked(true)
                // If another app holds locked focus, wait for GAIN instead of
                // starting muted forever. GAIN on a delayed request raises the gain.
                .setAcceptsDelayedFocusGain(true)
                .build();
    }

    /** Ask for focus right before the first PCM burst makes the track play. Never fatal. */
    private void requestFocus() {
        if (audioManager == null) return;
        synchronized (this) {
            if (!running || focus != null) return;
            // A new burst can request again even after a permanent loss in the previous one.
            focusLostForBurst = false;
            int generation = ++focusGeneration;
            FocusClaim claim = new FocusClaim(buildFocusRequest(generation), generation);
            focus = claim;
            int r;
            try {
                r = audioManager.requestAudioFocus(claim.request);
            } catch (RuntimeException e) {
                Log.w(TAG, "audio focus request failed", e);
                r = android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED;
            }
            boolean granted = r == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            boolean delayed = r == android.media.AudioManager.AUDIOFOCUS_REQUEST_DELAYED;
            // A failed or delayed request must stay silent. Only a synchronous grant
            // (or a later GAIN callback) may raise the track gain. This keeps guest audio
            // from playing over an already-locked call when no callback is guaranteed.
            focusGranted = granted;
            focusPending = delayed;  // DELAYED waits for a GAIN callback, does not retry
            focusGain = granted ? 1f : 0f;
            // Retry only an outright FAILED request, never a DELAYED one (it has a
            // callback) and never a permanent loss (wait for the next burst).
            long retryAt = (!granted && !delayed)
                    ? android.os.SystemClock.elapsedRealtime() + FOCUS_RETRY_MS : 0;
            if (!granted && !delayed) {
                // Android registered the listener before returning FAILED. Abandon the
                // rejected request to release that registration, while preserving the
                // retry deadline for a fresh request on the next slow-cadence attempt.
                releaseClaimLocked();
                nextFocusRetryMs = retryAt;
            } else {
                nextFocusRetryMs = 0;
            }
            Log.i(TAG, "audio focus request=" + r + " granted=" + granted
                    + " pending=" + delayed + " gain=" + focusGain + " generation=" + generation);
            // If stop() ran while the request was in flight, release the late grant now
            // instead of leaving a stopped activity holding focus.
            if ((granted || delayed) && !running) abandonFocus();
        }
    }

    /**
     * Retry an outright FAILED request on a slow cadence while this burst still plays.
     * A permanent loss or a DELAYED request must NOT be retried here: the former would
     * steal focus back from the app that just took it, the latter already has a callback.
     */
    private void retryFocusIfNeeded() {
        if (audioManager == null) return;
        synchronized (this) {
            if (!running || !trackWantsFocus || focus != null || focusLostForBurst) return;
            if (nextFocusRetryMs == 0 || android.os.SystemClock.elapsedRealtime() < nextFocusRetryMs) return;
        }
        requestFocus();
    }

    /**
     * Unregister the current request. Android registers its focus listener before a
     * request returns, so this is required for pending, granted, failed and permanently
     * lost claims alike. Callers hold the link lock.
     */
    private void releaseClaimLocked() {
        FocusClaim claim = focus;
        if (claim != null) {
            // Retire the generation before touching Android, so a queued callback from
            // this burst can no longer affect the next one.
            claim.abandoned = true;
            focus = null;
            try {
                audioManager.abandonAudioFocusRequest(claim.request);
            } catch (RuntimeException e) {
                Log.w(TAG, "audio focus abandon failed", e);
            }
        }
        focusGranted = false;
        focusPending = false;
        focusGain = 0f;
        appliedGain = -1f;
    }

    private void abandonFocus() {
        if (audioManager == null) return;
        synchronized (this) {
            // focusLostForBurst is deliberately kept: a permanent LOSS must last until a
            // new burst calls requestFocus(), not be cleared by its drain's abandon.
            releaseClaimLocked();
            nextFocusRetryMs = 0;
        }
    }

    void stop() {
        HostSocket s;
        Thread t;
        synchronized (this) {
            running = false;
            s = socket;
            t = thread;
        }
        latencyMs = 0;
        // Focus cleanup is the worker's job (see run()'s finally). Doing it here races
        // an in-flight request: stop() would see focusGranted=false and skip, then the
        // worker would receive a grant it never releases. Closing the socket and
        // interrupting below drive the worker to its finally where focus is abandoned.
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (t != null) t.interrupt();
    }

    private void updateWakeLock(boolean active) {
        if (active == wakeHeld) return;
        if (active) {
            try {
                if (wakeLock == null && app != null) {
                    PowerManager pm = app.getSystemService(PowerManager.class);
                    if (pm != null) {
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iDroid:audio");
                        wakeLock.setReferenceCounted(false);
                    }
                }
                if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
            } catch (RuntimeException e) {
                Log.w(TAG, "audio wake lock acquire failed", e);
            }
            wakeHeld = true;
        } else {
            try {
                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            } catch (RuntimeException e) {
                Log.w(TAG, "audio wake lock release failed", e);
            }
            wakeHeld = false;
        }
    }

    private void releaseWakeLock() {
        updateWakeLock(false);
        wakeLock = null;
    }

    private static int applyProfileToTrack(AudioTrack track, int rate, int frame,
                                           int minBytes, AudioBufferPolicy.Profile profile,
                                           boolean updateStartThreshold) {
        int capFrames = track.getBufferCapacityInFrames();
        if (capFrames <= 0) capFrames = Math.max(1, track.getBufferSizeInFrames());
        int minFrames = Math.max(1, minBytes / frame);
        int wantFrames = Math.max(minFrames, Math.min(capFrames, rate * profile.bufferMs / 1000));
        int applied = track.setBufferSizeInFrames(wantFrames);
        int bufFrames = applied > 0 ? applied : Math.max(1, track.getBufferSizeInFrames());
        if (updateStartThreshold && Build.VERSION.SDK_INT >= 31) {
            int target = Math.min(rate * profile.targetMs / 1000, Math.max(1, bufFrames / 2));
            track.setStartThresholdInFrames(target);
        }
        return bufFrames;
    }

    private static final class TrackParams {
        int bufFrames;
        int bufBytes;
        int target;
        int holdChunkFrames;
        int holdKeepFrames;
        int maxLagBytes;
        int keepBytes;
        byte[] cushion;
        ByteBuffer pcm;

        TrackParams(int bufLength) {
            pcm = ByteBuffer.allocateDirect(bufLength);
        }

        void apply(AudioTrack track, int rate, int frame, AudioBufferPolicy.Profile profile) {
            bufFrames = Math.max(1, track.getBufferSizeInFrames());
            bufBytes = bufFrames * frame;
            target = Math.min(rate * profile.targetMs / 1000, Math.max(1, bufFrames / 2));
            holdChunkFrames = Math.min(target, Math.max(1, rate * AudioIdlePolicy.HOLD_CHUNK_MS / 1000));
            holdKeepFrames = Math.min(target, Math.max(holdChunkFrames, rate * AudioIdlePolicy.HOLD_KEEP_MS / 1000));
            maxLagBytes = Math.max(bufBytes, rate * profile.maxLagMs / 1000 * frame);
            keepBytes = (target + rate * 15 / 1000) * frame;
            if (cushion == null || cushion.length != target * frame) {
                cushion = new byte[target * frame];
            }
            if (cushion.length > pcm.capacity()) {
                pcm = ByteBuffer.allocateDirect(cushion.length);
            }
        }
    }

    private static void drainTrackTail(AudioTrack track, long written, long played, int lastHead, int rate) {
        if (track == null) return;
        try {
            track.stop();
        } catch (IllegalStateException ignored) {
            return;
        }
        long remainingFrames = Math.max(0L, written - played);
        long maxWaitMs = Math.min(80L, remainingFrames * 1000L / Math.max(1, rate) + 15L);
        long deadline = android.os.SystemClock.uptimeMillis() + maxWaitMs;
        int prevHead = lastHead;
        long totalPlayed = played;
        while (totalPlayed < written && android.os.SystemClock.uptimeMillis() < deadline) {
            int head = track.getPlaybackHeadPosition();
            int delta = head - prevHead;
            if (delta > 0) {
                totalPlayed += delta;
                prevHead = head;
            }
            if (totalPlayed >= written) break;
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private AudioTrack replaceTrack(AudioTrack oldTrack, AudioAttributes attrs, int rate, int mask,
                                    int encoding, int frame, int minBytes,
                                    AudioBufferPolicy.Profile profile) {
        synchronized (this) {
            active = null;
        }
        if (oldTrack != null) {
            try { oldTrack.release(); } catch (RuntimeException ignored) { }
        }
        AudioTrack built = buildTrack(attrs, rate, mask, encoding, frame, minBytes, profile);
        synchronized (this) {
            if (!running) {
                built.release();
                return null;
            }
            active = built;
            route();
        }
        return built;
    }

    private static AudioTrack buildTrack(AudioAttributes attrs, int rate, int mask,
                                         int encoding, int frame, int minBytes,
                                         AudioBufferPolicy.Profile profile) {
        int capMs = profile.lowLatency
                ? profile.bufferMs
                : Math.max(AudioBufferPolicy.TRACK_CAPACITY_MS, profile.bufferMs);
        int capBytes = AudioBufferPolicy.alignToFrame(
                Math.max(minBytes, rate * capMs / 1000 * frame), frame);
        AudioTrack.Builder builder = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(rate).setChannelMask(mask)
                        .setEncoding(encoding).build())
                .setBufferSizeInBytes(capBytes)
                .setTransferMode(AudioTrack.MODE_STREAM);
        if (profile.lowLatency) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
        }
        AudioTrack built = builder.build();
        if (!profile.lowLatency) {
            applyProfileToTrack(built, rate, frame, minBytes, profile, true);
        }
        return built;
    }

    private static void raiseAudioPriority() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (SecurityException | IllegalArgumentException e) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            } catch (SecurityException | IllegalArgumentException ignored) {
            }
        }
    }

    private void run() {
        raiseAudioPriority();
        byte[] header = new byte[16];
        AudioTimestamp ts = new AudioTimestamp();
        int attempt = 0;
        while (running) {
            AudioTrack track = null;
            try (HostSocket s = HostSocket.connect(path)) {
                synchronized (this) {
                    if (!running) break;
                    socket = s;
                }
                DataInputStream in = new DataInputStream(s.getInputStream());
                in.readFully(header);
                ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                int magic = h.getInt(), rate = h.getInt(), channels = h.getInt(), bits = h.getInt();
                if (magic != FORMAT || (bits != 16 && bits != 32) || channels < 1 || channels > 2 || rate < 8000 || rate > 192000)
                    throw new IOException("unexpected format");
                int encoding = bits == 32 ? AudioFormat.ENCODING_PCM_FLOAT : AudioFormat.ENCODING_PCM_16BIT;
                int frame = channels * (bits / 8);
                int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
                int minBytes = AudioTrack.getMinBufferSize(rate, mask, encoding);
                if (minBytes <= 0) throw new IOException("AudioTrack.getMinBufferSize: " + minBytes);
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
                boolean activeBg = background;
                boolean activeSysFx = systemAudioEffects();
                AudioBufferPolicy.Profile profile = AudioBufferPolicy.Profile.select(activeBg, activeSysFx);
                boolean activeLowLatency = profile.lowLatency;
                boolean pendingTrackRebuild = false;
                boolean pendingStartThreshold = false;
                track = buildTrack(attrs, rate, mask, encoding, frame, minBytes, profile);
                appliedGain = -1f;  // a fresh track starts at full volume; reapply focus gain
                synchronized (this) {
                    if (!running) break;
                    active = track;
                    route();
                }
                byte[] buf = new byte[Math.max(frame, rate / 100 * frame)];  // up to 10 ms per read
                TrackParams tp = new TrackParams(buf.length);
                tp.apply(track, rate, frame, profile);
                // Start as soon as the cushion is queued. A short alert may never fill the
                // whole track, which is the default start threshold on streaming tracks.
                if (Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(tp.target);
                // Reset retry backoff only after format validation and AudioTrack init succeed.
                attempt = 0;
                AudioCatchUp catchUp = new AudioCatchUp(rate, channels, bits, buf);
                int carry = 0;
                float level = 0;
                long written = 0;
                long played = 0;
                long realEndFrame = 0;
                int lastHead = 0;
                int playing = rate;
                boolean rateAdjustable = true;
                boolean trackActive = false;
                boolean handoffPriming = false;
                long drainDeadline = 0;
                long profileSettleUntilMs = 0L;
                int halLatencyMs = DEFAULT_HAL_MS;
                AudioIdlePolicy idlePolicy = new AudioIdlePolicy();
                idlePolicy.setBackground(activeBg);
                while (running) {
                    if (background != activeBg) {
                        boolean wasBg = activeBg;
                        activeBg = background;
                        profile = AudioBufferPolicy.Profile.select(activeBg, activeSysFx);
                        idlePolicy.setBackground(activeBg);
                        updateWakeLock(trackActive && activeBg);
                        long transNow = android.os.SystemClock.uptimeMillis();
                        boolean holdingNow = idlePolicy.isHolding();
                        AudioBufferPolicy.Transition tr = AudioBufferPolicy.transition(
                                trackActive, holdingNow, activeLowLatency, profile.lowLatency);
                        if (tr == AudioBufferPolicy.Transition.RESIZE_IN_PLACE && track != null) {
                            if (!profile.lowLatency) {
                                applyProfileToTrack(track, rate, frame, minBytes, profile, !trackActive);
                                pendingStartThreshold = trackActive;
                            }
                            tp.apply(track, rate, frame, profile);
                            pendingTrackRebuild = false;
                            if (trackActive) {
                                s.setSoTimeout(AudioBufferPolicy.transitionTimeoutMs(
                                        holdingNow, idlePolicy.nextWaitMs(transNow, AudioIdlePolicy.HOLD_CHUNK_MS),
                                        profile.idleMs));
                                profileSettleUntilMs = (wasBg && !activeBg)
                                        ? transNow + AudioBufferPolicy.PROFILE_SETTLE_MS
                                        : 0L;
                            } else {
                                level = tp.target;
                                profileSettleUntilMs = 0L;
                            }
                        } else if (tr == AudioBufferPolicy.Transition.HANDOFF_TO_LARGE_BUFFER) {
                            // Continuous fg low-latency -> bg large-buffer: drain the short ~25 ms
                            // tail without discarding it, then switch to the 400 ms track and prime
                            // with real incoming socket PCM (no zero-PCM cushion inserted).
                            drainTrackTail(track, written, played, lastHead, rate);
                            track = replaceTrack(track, attrs, rate, mask, encoding, frame, minBytes, profile);
                            if (track == null) break;
                            activeLowLatency = profile.lowLatency;
                            pendingTrackRebuild = false;
                            tp.apply(track, rate, frame, profile);
                            if (Build.VERSION.SDK_INT >= 31) {
                                int compactStart = Math.min(
                                        rate * AudioBufferPolicy.FG_LL_TARGET_MS / 1000,
                                        Math.max(1, tp.bufFrames / 2));
                                track.setStartThresholdInFrames(compactStart);
                                pendingStartThreshold = true;
                            }
                            float g = focusGain;
                            try {
                                track.setVolume(g);
                                appliedGain = g;
                            } catch (IllegalStateException e) {
                                return;
                            }
                            written = 0;
                            played = 0;
                            realEndFrame = 0;
                            lastHead = track.getPlaybackHeadPosition();
                            playing = rate;
                            rateAdjustable = true;
                            level = tp.target;
                            profileSettleUntilMs = 0L;
                            handoffPriming = true;
                            track.play();
                            s.setSoTimeout(AudioBufferPolicy.transitionTimeoutMs(
                                    holdingNow, idlePolicy.nextWaitMs(transNow, AudioIdlePolicy.HOLD_CHUNK_MS),
                                    profile.idleMs));
                        } else if (tr == AudioBufferPolicy.Transition.SHRINK_AND_DEFER_REBUILD && track != null) {
                            // Continuous bg large-buffer -> fg low-latency: immediately shrink the
                            // active buffer/lag targets inside the existing track capacity and defer
                            // recreating with PERFORMANCE_MODE_LOW_LATENCY until the next burst boundary.
                            applyProfileToTrack(track, rate, frame, minBytes, profile, false);
                            tp.apply(track, rate, frame, profile);
                            pendingStartThreshold = true;
                            pendingTrackRebuild = true;
                            profileSettleUntilMs = transNow + AudioBufferPolicy.PROFILE_SETTLE_MS;
                            s.setSoTimeout(AudioBufferPolicy.transitionTimeoutMs(
                                    holdingNow, idlePolicy.nextWaitMs(transNow, AudioIdlePolicy.HOLD_CHUNK_MS),
                                    profile.idleMs));
                        } else if (tr == AudioBufferPolicy.Transition.REBUILD_NOW) {
                            if (trackActive) {
                                try { track.stop(); } catch (IllegalStateException ignored) { }
                                idlePolicy.onStopped(transNow);
                                trackActive = false;
                                handoffPriming = false;
                                drainDeadline = 0;
                                latencyMs = 0;
                                written = 0;
                                played = 0;
                                realEndFrame = 0;
                                s.setSoTimeout(0);
                                setPlaying(false);
                                updateWakeLock(false);
                                abandonFocus();
                            }
                            track = replaceTrack(track, attrs, rate, mask, encoding, frame, minBytes, profile);
                            if (track == null) break;
                            activeLowLatency = profile.lowLatency;
                            pendingTrackRebuild = false;
                            pendingStartThreshold = false;
                            profileSettleUntilMs = 0L;
                            appliedGain = -1f;
                            tp.apply(track, rate, frame, profile);
                            if (Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(tp.target);
                            playing = rate;
                            rateAdjustable = true;
                            level = tp.target;
                        }
                    }
                    // A denied request has no callback: retry on a slow cadence, but only
                    // while real guest audio is playing (never during silence hold or idle).
                    if (trackWantsFocus) retryFocusIfNeeded();
                    // Apply focus gain once per cycle (only on change). Duck/silence never
                    // stops the reader: the socket keeps draining so the guest never stalls.
                    float gain = focusGain;
                    if (gain != appliedGain) {
                        try {
                            track.setVolume(gain);
                            appliedGain = gain;
                        } catch (IllegalStateException e) {
                            return;  // track released under us
                        }
                    }
                    int joined = 0;
                    if (trackActive && carry == 0) {
                        int avail = in.available();
                        int head = track.getPlaybackHeadPosition();
                        int delta = head - lastHead;
                        if (delta > 0) {
                            played += delta;
                            lastHead = head;
                        }
                        long aheadFrames = written - played;
                        if (profileSettleUntilMs > 0L) {
                            long settleTarget = (long) tp.target + Math.max(rate * 15L / 1000L, tp.target / 3L);
                            if (aheadFrames <= settleTarget
                                    || android.os.SystemClock.uptimeMillis() >= profileSettleUntilMs) {
                                profileSettleUntilMs = 0L;
                            }
                        }
                        long totalLagBytes = Math.max(0L, aheadFrames) * frame + avail;
                        long effectiveMaxLagBytes = profileSettleUntilMs > 0L
                                ? Math.max(tp.maxLagBytes, (long) rate * AudioBufferPolicy.TRACK_CAPACITY_MS / 1000 * frame)
                                : tp.maxLagBytes;
                        if (totalLagBytes > effectiveMaxLagBytes && avail >= frame) {
                            joined = catchUp.readJoin(in, avail, totalLagBytes - tp.keepBytes);
                        }
                    }
                    int n = joined;
                    if (n == 0) {
                        try {
                            n = in.read(buf, carry, buf.length - carry);
                        } catch (SocketTimeoutException e) {
                            n = 0;
                        }
                    }
                    // A clean speaker close can follow the final PCM write immediately.
                    // Drain on EOF too, before release discards the queued frames.
                    if (n <= 0) {
                        if (trackActive && running) {
                            // Older releases wait for a full buffer before starting. Finish
                            // priming short clips with silence so their first frames play.
                            if (Build.VERSION.SDK_INT < 31 && written < tp.bufFrames) {
                                while (written < tp.bufFrames) {
                                    int pad = (int) Math.min(tp.target, tp.bufFrames - written);
                                    writeFully(track, tp.pcm, tp.cushion, pad * frame);
                                    written += pad;
                                }
                            }
                            // Keep the track running until the real audio tail has played, then
                            // hold briefly with bounded silence on transient socket timeouts so
                            // rapid inter-burst gaps do not trigger AudioTrack stop/start churn.
                            long now = android.os.SystemClock.uptimeMillis();
                            if (drainDeadline == 0) drainDeadline = now + profile.drainMs;
                            int delta = track.getPlaybackHeadPosition() - lastHead;
                            if (delta > 0) {
                                played += delta;
                                lastHead += delta;
                            }
                            long remainingReal = realEndFrame - played;
                            if (AudioIdlePolicy.isRealAudioRemaining(realEndFrame, played) && now < drainDeadline) {
                                int waitMs = (int) Math.min(profile.idleMs, (remainingReal * 1000 + rate - 1) / rate);
                                if (n < 0) {
                                    // EOF reads return immediately. Wait for the head instead.
                                    try {
                                        Thread.sleep(waitMs);
                                    } catch (InterruptedException stop) {
                                        return;
                                    }
                                } else {
                                    s.setSoTimeout(waitMs);
                                }
                                continue;
                            }
                            // Only silence remains (or drain timed out): zero reported haptic latency.
                            boolean realAudioTimedOut = AudioIdlePolicy.isRealAudioRemaining(realEndFrame, played);
                            latencyMs = 0;
                            if (n == 0 && running && !realAudioTimedOut) {
                                idlePolicy.beginHold(now);
                                if (idlePolicy.shouldKeepHolding(now)) {
                                    // Real audio drained: end both media controls and focus demand
                                    // independently of the AudioTrack silence hold.
                                    setPlaying(false);
                                    abandonFocus();
                                    long aheadFrames = written - played;
                                    int pad = AudioIdlePolicy.silencePadFrames(aheadFrames, tp.holdKeepFrames);
                                    if (pad > 0) {
                                        writeFully(track, tp.pcm, tp.cushion, pad * frame);
                                        written += pad;
                                    }
                                    s.setSoTimeout(idlePolicy.nextWaitMs(now, AudioIdlePolicy.HOLD_CHUNK_MS));
                                    continue;
                                }
                            }
                            track.stop();
                            if (rateAdjustable && playing != rate) {
                                track.setPlaybackRate(rate);
                                playing = rate;
                            }
                            idlePolicy.onStopped(now);
                            trackActive = false;
                            handoffPriming = false;
                            drainDeadline = 0;
                            profileSettleUntilMs = 0L;
                            latencyMs = 0;
                            written = 0;
                            played = 0;
                            realEndFrame = 0;
                            s.setSoTimeout(0);
                            setPlaying(false);
                            updateWakeLock(false);
                            abandonFocus();
                            if (pendingTrackRebuild || background != activeBg) {
                                activeBg = background;
                                profile = AudioBufferPolicy.Profile.select(activeBg, activeSysFx);
                                idlePolicy.setBackground(activeBg);
                                if (profile.lowLatency != activeLowLatency || pendingTrackRebuild) {
                                    track = replaceTrack(track, attrs, rate, mask, encoding, frame, minBytes, profile);
                                    if (track == null) break;
                                    activeLowLatency = profile.lowLatency;
                                    appliedGain = -1f;
                                    playing = rate;
                                    rateAdjustable = true;
                                } else if (!profile.lowLatency) {
                                    applyProfileToTrack(track, rate, frame, minBytes, profile, true);
                                }
                                tp.apply(track, rate, frame, profile);
                                if (Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(tp.target);
                                pendingTrackRebuild = false;
                                pendingStartThreshold = false;
                            } else if (pendingStartThreshold) {
                                if (Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(tp.target);
                                pendingStartThreshold = false;
                            }
                        }
                        if (n < 0) break;
                        continue;
                    }
                    int total = carry + n;
                    int usable = total - (total % frame);
                    int rem = total - usable;
                    if (usable == 0) {
                        carry = rem;
                        continue;
                    }
                    long realNow = android.os.SystemClock.uptimeMillis();
                    boolean wasHolding = idlePolicy.isHolding();
                    idlePolicy.onRealAudio(realNow);
                    if (drainDeadline != 0 || wasHolding) {
                        drainDeadline = 0;
                        if (wasHolding && trackActive) {
                            // Re-establish focus and gain before writing resumed real PCM.
                            setPlaying(true);
                            requestFocus();
                            float resumeGain = focusGain;
                            try {
                                track.setVolume(resumeGain);
                                appliedGain = resumeGain;
                            } catch (IllegalStateException e) {
                                return;
                            }
                        }
                        if (trackActive) s.setSoTimeout(profile.idleMs);
                    }
                    if (!trackActive) {
                        // Recheck profile after a blocking idle read so the first PCM after a
                        // handoff starts with the new profile while keeping the bytes already read.
                        if (background != activeBg || pendingTrackRebuild || pendingStartThreshold) {
                            activeBg = background;
                            profile = AudioBufferPolicy.Profile.select(activeBg, activeSysFx);
                            idlePolicy.setBackground(activeBg);
                            if (profile.lowLatency != activeLowLatency || pendingTrackRebuild) {
                                track = replaceTrack(track, attrs, rate, mask, encoding, frame, minBytes, profile);
                                if (track == null) break;
                                activeLowLatency = profile.lowLatency;
                                appliedGain = -1f;
                                playing = rate;
                                rateAdjustable = true;
                            } else if (!profile.lowLatency) {
                                applyProfileToTrack(track, rate, frame, minBytes, profile, true);
                            }
                            tp.apply(track, rate, frame, profile);
                            if (Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(tp.target);
                            pendingTrackRebuild = false;
                            pendingStartThreshold = false;
                            profileSettleUntilMs = 0L;
                        }
                        // A fresh burst is starting: focus is wanted again. This must precede
                        // requestFocus()/retryFocusIfNeeded() and any GAIN callback.
                        setPlaying(true);
                        // Claim focus the moment the guest actually has audio to play — not at
                        // boot, so an idle guest does not block Android's own music.
                        requestFocus();
                        // Apply the just-granted gain BEFORE play(), so a synchronous grant
                        // is never heard at full volume for one buffer. A denied request
                        // leaves gain at 0 and the frames are written but inaudible.
                        float startGain = focusGain;
                        try { track.setVolume(startGain); } catch (IllegalStateException e) { return; }
                        appliedGain = startGain;
                        lastHead = track.getPlaybackHeadPosition();
                        written = 0;
                        played = 0;
                        realEndFrame = 0;
                        handoffPriming = false;
                        // Prime <= half the track buffer before play() so start never blocks
                        // and AudioFlinger sees data on its first mixer cycle (zero startup underrun).
                        int cw = writeFully(track, tp.pcm, tp.cushion, tp.cushion.length);
                        written += cw / frame;
                        latencyMs = clampSyncMs(halLatencyMs + tp.target * 1000 / rate);
                        track.play();
                        trackActive = true;
                        updateWakeLock(activeBg);
                        int w = writeFully(track, tp.pcm, buf, usable);
                        written += w / frame;
                        realEndFrame = written;
                        level = tp.target;
                        latencyMs = clampSyncMs(halLatencyMs + (int) (written * 1000L / rate));
                        s.setSoTimeout(profile.idleMs);
                    } else {
                        int head = track.getPlaybackHeadPosition();
                        int delta = head - lastHead;
                        if (delta > 0) {
                            played += delta;
                            lastHead = head;
                        }
                        long ahead = written - played;
                        if (joined != 0) catchUp.blend(joined, ahead <= 0 && !handoffPriming);
                        if (ahead <= 0 && !handoffPriming) {
                            // Underrun after a host stall: re-prime a short jitter cushion.
                            int cw = writeFully(track, tp.pcm, tp.cushion, tp.cushion.length);
                            written += cw / frame;
                            ahead = cw / frame;
                            level = tp.target;
                        }
                        handoffPriming = false;
                        // Clock drift compensation when AudioTrack allows playback-rate adjustment.
                        // FastMixer tracks run at fixed native rate and reject setPlaybackRate().
                        if (rateAdjustable) {
                            level += (ahead - level) / 50f;
                            int now = AudioBufferPolicy.computeTargetRate(rate, level, tp.target, playing, activeBg);
                            if (now != playing) {
                                if (track.setPlaybackRate(now) == AudioTrack.SUCCESS) {
                                    playing = now;
                                } else {
                                    rateAdjustable = false;
                                    playing = rate;
                                }
                            }
                        }
                        int w = writeFully(track, tp.pcm, buf, usable);
                        written += w / frame;
                        realEndFrame = written;
                        long queuedFrames = Math.max(0L, written - played);
                        int queuedMs = (int) (queuedFrames * 1000L / rate);
                        int measured = measureLatencyMs(track, ts, written, rate, queuedMs);
                        if (measured >= 0) {
                            halLatencyMs = Math.max(0, Math.min(MAX_SYNC_MS, measured - queuedMs));
                            latencyMs = clampSyncMs(measured);
                        } else {
                            latencyMs = clampSyncMs(halLatencyMs + queuedMs);
                        }
                    }
                    if (rem > 0) System.arraycopy(buf, usable, buf, 0, rem);
                    carry = rem;
                }
            } catch (IOException | RuntimeException e) {
                if (running) Log.d(TAG, "audio link reconnect", e);
            } finally {
                latencyMs = 0;
                synchronized (this) {
                    socket = null;
                    active = null;
                }
                if (track != null) track.release();
                // The worker owns focus cleanup across its whole lifetime. stop() closes
                // the socket and interrupts, which lands here even if a request was in
                // flight, so a stopped activity can never keep audio focus. No burst is
                // active now, so a late GAIN for a pending request is released too.
                setPlaying(false);
                releaseWakeLock();
                abandonFocus();
            }
            try {
                Thread.sleep(BootWait.retryDelayMs(attempt++, 500));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static int writeFully(AudioTrack track, ByteBuffer pcm, byte[] samples, int length) throws IOException {
        pcm.clear();
        pcm.put(samples, 0, length);
        pcm.flip();
        while (pcm.hasRemaining()) {
            int n = track.write(pcm, pcm.remaining(), AudioTrack.WRITE_BLOCKING);
            if (n <= 0) throw new IOException("AudioTrack write: " + n);
        }
        return length;
    }

    /**
     * Computes how long until the frame at `written` leaves the speaker, using AudioTrack's
     * presentation timestamp. Returns -1 when no valid timestamp is available yet.
     */
    private static int measureLatencyMs(AudioTrack track, AudioTimestamp ts, long written, int rate, int queuedMs) {
        if (!track.getTimestamp(ts)) return -1;
        if (ts.framePosition < 0 || ts.framePosition > written) return -1;
        long nowNs = System.nanoTime();
        long presentNs = ts.nanoTime + (written - ts.framePosition) * 1_000_000_000L / rate;
        long delayMs = (presentNs - nowNs) / 1_000_000L;
        if (delayMs < queuedMs - 20 || delayMs > MAX_SYNC_MS * 2L) return -1;
        return (int) Math.max(0L, delayMs);
    }

    private static int clampSyncMs(int ms) {
        return Math.max(0, Math.min(MAX_SYNC_MS, ms));
    }
}
