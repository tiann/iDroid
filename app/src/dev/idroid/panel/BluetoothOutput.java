// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.EncryptionStatus;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.LocalSocket;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** One guest link, either verified A2DP (kept alive in background when enabled) or a CarPlay iAP2 socket. */
final class BluetoothOutput implements BluetoothSink.Output, Runnable {
    private static final AudioAttributes MEDIA = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();

    private static final class FocusClaim {
        final AudioFocusRequest request;
        final int generation;
        boolean abandoned;  // guarded by owning BluetoothOutput

        FocusClaim(AudioFocusRequest request, int generation) {
            this.request = request;
            this.generation = generation;
        }
    }

    private final Context context;
    private final AudioManager audioManager;
    private final BluetoothDevice device;
    private final LocalSocket socket;
    private final FileDescriptor fd;
    private final int generation;
    private final BluetoothCarPlay.Session car;
    private volatile boolean stopped;
    private volatile AudioLink.Listener listener;
    private volatile boolean playing;
    private volatile boolean focusLostForBurst;
    private AudioTrack track;
    private FocusClaim focus;
    private int focusGeneration;
    private boolean focusGranted;
    private boolean focusPending;
    private long nextFocusRetryMs;
    private volatile float focusGain = 0f;
    private float appliedGain = -1f;
    private PowerManager.WakeLock wakeLock;
    private boolean keepAliveHeld;

    BluetoothOutput(Context context, BluetoothDevice device, LocalSocket socket, BluetoothCarPlay.Session car) {
        this.context = context.getApplicationContext();
        this.audioManager = this.context.getSystemService(AudioManager.class);
        if (this.audioManager == null) focusGain = 1f;
        this.device = device;
        this.socket = socket;
        fd = socket.getFileDescriptor();
        generation = Kernel.generation();
        this.car = car;
    }

    boolean isA2dp() {
        return car == null;
    }

    boolean isAlive() {
        return !stopped;
    }

    boolean playing() {
        return playing && !focusLostForBurst;
    }

    /** Attaches or clears the listener notified of playback state and permanent focus loss. */
    void listen(AudioLink.Listener l) {
        boolean notifyLost;
        synchronized (this) {
            listener = l;
            notifyLost = l != null && playing && focusLostForBurst;
        }
        if (notifyLost) l.onFocusLost();
    }

    private void setPlaying(boolean on) {
        AudioLink.Listener l;
        synchronized (this) {
            if (playing == on) return;
            playing = on;
            l = listener;
        }
        if (l != null) l.onPlaying();
    }

    private static boolean matches(AudioDeviceInfo port, BluetoothDevice device) {
        return port != null && port.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                && device.getAddress().equalsIgnoreCase(port.getAddress());
    }

    // Before a player exists, getAudioDevicesForAttributes can predict
    // the speaker even with a connected A2DP port. Inspect the actual
    // output ports and reject multiple sinks or redacted addresses.
    private static AudioDeviceInfo port(Context context) {
        AudioManager manager = context.getSystemService(AudioManager.class);
        if (manager == null) return null;
        AudioDeviceInfo result = null;
        for (AudioDeviceInfo info : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (info.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue;
            if (result != null) return null;
            result = info;
        }
        return result;
    }

    static BluetoothDevice active(Context context, BluetoothAdapter adapter) {
        AudioDeviceInfo info = port(context);
        if (info == null) return null;
        String address = info.getAddress().toUpperCase(Locale.ROOT);
        if (!BluetoothAdapter.checkBluetoothAddress(address)) return null;
        BluetoothDevice device = adapter.getRemoteDevice(address);
        return keySize(context, device) != 0 ? device : null;
    }

    // A bond by itself is not an audio connection. Do not change the host's
    // active device, connect a profile, or accept an ambiguous media route.
    static int keySize(Context context, BluetoothDevice device) {
        BluetoothAdapter adapter = BluetoothLink.adapter(context);
        if (adapter == null || adapter.getProfileConnectionState(BluetoothProfile.A2DP)
                != BluetoothProfile.STATE_CONNECTED || !matches(port(context), device)
                || device.getBondStatus(BluetoothDevice.TRANSPORT_BREDR) == null) return 0;
        EncryptionStatus status = device.getEncryptionStatus(BluetoothDevice.TRANSPORT_BREDR);
        int bytes = status == null ? 0 : status.getKeySize();
        return bytes >= 7 && bytes <= 16 ? bytes : 0;
    }

    private static void raiseAudioPriority() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (SecurityException | IllegalArgumentException e) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            } catch (SecurityException | IllegalArgumentException ignored) { }
        }
    }

    private void onFocusChange(int gen, int change) {
        AudioLink.Listener notifyLost = null;
        synchronized (this) {
            FocusClaim claim = focus;
            if (stopped || claim == null || claim.abandoned || claim.generation != gen) return;
            switch (change) {
                case AudioManager.AUDIOFOCUS_GAIN:
                    if (track == null) {
                        abandonFocusLocked();
                        break;
                    }
                    focusGranted = true;
                    focusPending = false;
                    focusLostForBurst = false;
                    focusGain = 1f;
                    break;
                case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                    focusGain = focusGranted ? 0.25f : 0f;
                    break;
                case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                    focusGain = 0f;
                    break;
                case AudioManager.AUDIOFOCUS_LOSS:
                    focusLostForBurst = true;
                    releaseClaimLocked();
                    notifyLost = listener;
                    break;
                default:
                    break;
            }
        }
        if (notifyLost != null) notifyLost.onFocusLost();
    }

    private void requestFocusLocked() {
        if (audioManager == null) {
            focusGain = 1f;
            return;
        }
        if (stopped || focus != null) return;
        focusLostForBurst = false;
        int gen = ++focusGeneration;
        AudioFocusRequest req = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(MEDIA)
                .setOnAudioFocusChangeListener(change -> onFocusChange(gen, change))
                .setWillPauseWhenDucked(true)
                .setAcceptsDelayedFocusGain(true)
                .build();
        FocusClaim claim = new FocusClaim(req, gen);
        focus = claim;
        int r;
        try {
            r = audioManager.requestAudioFocus(claim.request);
        } catch (RuntimeException e) {
            r = AudioManager.AUDIOFOCUS_REQUEST_FAILED;
        }
        boolean granted = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        boolean delayed = r == AudioManager.AUDIOFOCUS_REQUEST_DELAYED;
        focusGranted = granted;
        focusPending = delayed;
        focusGain = granted ? 1f : 0f;
        if (!granted && !delayed) {
            releaseClaimLocked();
            nextFocusRetryMs = SystemClock.elapsedRealtime() + BluetoothAudioPolicy.FOCUS_RETRY_MS;
        } else {
            nextFocusRetryMs = 0L;
        }
    }

    private void retryFocusIfNeededLocked(long nowMs) {
        if (audioManager == null || stopped || track == null) return;
        if (BluetoothAudioPolicy.shouldRetryFocus(focus != null, focusLostForBurst, nowMs, nextFocusRetryMs)) {
            requestFocusLocked();
        }
    }

    private void releaseClaimLocked() {
        FocusClaim claim = focus;
        if (claim != null) {
            claim.abandoned = true;
            focus = null;
            if (audioManager != null) {
                try {
                    audioManager.abandonAudioFocusRequest(claim.request);
                } catch (RuntimeException ignored) { }
            }
        }
        focusGranted = false;
        focusPending = false;
        focusGain = audioManager == null ? 1f : 0f;
        appliedGain = -1f;
    }

    private void abandonFocusLocked() {
        releaseClaimLocked();
        nextFocusRetryMs = 0L;
    }

    private void acquireKeepAliveLocked() {
        if (keepAliveHeld) return;
        try {
            if (wakeLock == null) {
                PowerManager pm = context.getSystemService(PowerManager.class);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iDroid:bt-audio");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (RuntimeException ignored) { }
        requestFocusLocked();
        keepAliveHeld = true;
    }

    private void releaseKeepAliveLocked() {
        if (keepAliveHeld) keepAliveHeld = false;
        abandonFocusLocked();
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (RuntimeException ignored) { }
    }

    @Override public void run() {
        if (car == null) raiseAudioPriority();
        BluetoothSink sink = car == null ? new BluetoothSink(this) : new BluetoothSink(this, car, false);
        try (LocalSocket owned = socket) {
            StructPollfd p = new StructPollfd();
            p.fd = fd;
            p.events = (short) OsConstants.POLLIN;
            StructPollfd[] fds = {p};
            byte[] data = new byte[BluetoothSink.MTU + 5];
            long checkAt = 0;
            long discoverAt = car == null || !CarPlay.enabled(context) ? Long.MAX_VALUE
                    : SystemClock.elapsedRealtime() + 1500;
            while (!stopped && generation == Kernel.generation()) {
                long now = SystemClock.elapsedRealtime();
                if (now >= checkAt) {
                    if (car != null) {
                        if (!Kernel.carPlayBluetooth() || !BluetoothLink.permitted(context) || car.keySize() < 0) break;
                    } else if (keySize(context, device) == 0) break;
                    checkAt = now + 250;
                }
                if (now >= discoverAt) {
                    discoverAt = Long.MAX_VALUE;
                    sink.startCarPlayClient();
                }
                if (car != null) car.pump();
                if (Os.poll(fds, car != null ? 10 : 250) == 0) continue;
                if (p.revents != OsConstants.POLLIN) break;
                int n = Os.read(fd, data, 0, data.length);
                if (n <= 0 || n == data.length || stopped) break;
                sink.receive(Arrays.copyOf(data, n));
            }
        } catch (ErrnoException | IOException | RuntimeException ignored) {
            // Peer closed, invalid packet or lost permission. Drop the guest link.
        } finally {
            sink.close();
            stop();
        }
    }

    @Override public void send(byte[] pdu) throws IOException {
        try {
            if (stopped || Os.write(fd, pdu, 0, pdu.length) != pdu.length) throw new IOException();
        } catch (ErrnoException e) {
            throw new IOException(e);
        }
    }

    @Override public void play(int rate, short[] samples, int count) throws IOException {
        if (car != null) throw new IOException("No A2DP route");
        AudioTrack player;
        boolean startedNow = false;
        float gain;
        boolean needVolumeUpdate;
        synchronized (this) {
            if (stopped) throw new IOException();
            if (track == null) {
                AudioDeviceInfo target = port(context);
                if (!matches(target, device)) throw new IOException();
                int minBytes = AudioTrack.getMinBufferSize(
                        rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                int bufBytes = BluetoothAudioPolicy.bufferBytes(rate, minBytes);
                track = new AudioTrack.Builder()
                        .setAudioAttributes(MEDIA)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .setSampleRate(rate).build())
                        .setBufferSizeInBytes(bufBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                        .build();
                if (!track.setPreferredDevice(target)) throw new IOException();
                if (Build.VERSION.SDK_INT >= 31) {
                    int bufFrames = Math.max(1, track.getBufferSizeInFrames());
                    track.setStartThresholdInFrames(BluetoothAudioPolicy.startThresholdFrames(rate, bufFrames));
                }
                acquireKeepAliveLocked();
                appliedGain = -1f;
                track.setVolume(focusGain);
                appliedGain = focusGain;
                track.play();
                startedNow = true;
            } else {
                retryFocusIfNeededLocked(SystemClock.elapsedRealtime());
            }
            player = track;
            gain = focusGain;
            needVolumeUpdate = gain != appliedGain;
            if (needVolumeUpdate) appliedGain = gain;
        }
        // The preferred device is only a hint. Verify the actual routes
        // for every batch, including after the track has started playing.
        List<AudioDeviceInfo> routes = player.getRoutedDevices();
        if (routes.size() != 1 || !matches(routes.get(0), device) || stopped) throw new IOException();
        if (needVolumeUpdate) {
            try {
                player.setVolume(gain);
            } catch (IllegalStateException e) {
                throw new IOException(e);
            }
        }
        if (startedNow) setPlaying(true);
        if (stopped || player.write(samples, 0, count) != count) throw new IOException();
    }

    @Override public void pause() {
        AudioTrack player;
        synchronized (this) {
            player = track;
            track = null;
            releaseKeepAliveLocked();
        }
        if (player != null) {
            try {
                player.pause();
                player.flush();
            } finally {
                player.release();
            }
        }
        setPlaying(false);
    }

    void stop() {
        synchronized (this) {
            stopped = true;
        }
        pause();
        if (car != null) car.close();
        BluetoothLink.shutdown(fd);
    }
}
