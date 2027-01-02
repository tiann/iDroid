// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Verifies two-way volume step quantization prevents 15-step Android vs 16-step iOS echo loops. */
public final class VolumeSyncTest {
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError("FAIL: " + label);
        System.out.println("ok: " + label);
    }

    private static Set<String> setOf(String... addrs) {
        return addrs.length == 0
                ? Collections.<String>emptySet()
                : new HashSet<>(Arrays.asList(addrs));
    }

    public static void main(String[] args) {
        // Reproduces the 15-step Android vs 16-step iOS midpoint bug:
        // iOS sends 8/16 = 0.5f, Android rounds to step 8/15 = 0.53333336f.
        // Without recording the quantized level, |8/15f - 0.5f| = 0.03333336f > 0.5f/15f,
        // causing volumePoll to echo the volume back to iOS and repeatedly blink the HUD.
        int max15 = 15;
        float iosHalf = 8f / 16f;
        int step = VolumeSync.toStep(iosHalf, max15);
        check(step == 8, "0.5f rounds to Android step 8 of 15");
        float applied = VolumeSync.quantize(iosHalf, max15);
        float polled = step / (float) max15;
        check(!VolumeSync.hasChanged(polled, applied, max15),
                "polled Android step does not echo back after guest 0.5f");

        // Every iOS 16-step level across common Android maxVolume scales must settle without echo.
        int[] scales = {15, 25, 30, 150};
        for (int max : scales) {
            for (int iosStep = 0; iosStep <= 16; iosStep++) {
                float guest = iosStep / 16f;
                int androidStep = VolumeSync.toStep(guest, max);
                float sent = VolumeSync.quantize(guest, max);
                float readBack = androidStep / (float) max;
                if (VolumeSync.hasChanged(readBack, sent, max)) {
                    throw new AssertionError("FAIL: echo on max=" + max + " iosStep=" + iosStep);
                }
            }
        }
        System.out.println("ok: all 17 iOS steps settle across Android scales 15/25/30/150");

        // Real single-step changes on Android must still be detected and forwarded to iOS.
        for (int max : scales) {
            for (int s = 0; s < max; s++) {
                float cur = s / (float) max;
                float next = (s + 1) / (float) max;
                if (!VolumeSync.hasChanged(next, cur, max)) {
                    throw new AssertionError("FAIL: missed +1 step at max=" + max + " s=" + s);
                }
                if (!VolumeSync.hasChanged(cur, next, max)) {
                    throw new AssertionError("FAIL: missed -1 step at max=" + max + " s=" + s);
                }
            }
        }
        System.out.println("ok: all real +/-1 Android step changes are detected");

        // Initial unset sentVolume (-1) always reports changed, and out-of-range inputs clamp.
        check(VolumeSync.hasChanged(0f, -1f, max15), "unset sentVolume triggers initial sync");
        check(VolumeSync.toStep(-0.5f, max15) == 0, "negative volume clamps to 0");
        check(VolumeSync.toStep(1.5f, max15) == max15, "volume > 1 clamps to maxVolume");

        // Host-only Android Bluetooth headsets on API 36 (unsupported) and on API 37 before
        // any macOS guest pairing/session must NOT pin iDroid Speakers or disable volume sync.
        String headsetA = "AA:AA:AA:AA:AA:01";
        String headsetB = "BB:BB:BB:BB:BB:02";
        VolumeSync.MacSpeakerSync macSync = new VolumeSync.MacSpeakerSync();
        check(!macSync.isolated(), "macOS speaker starts unisolated");
        check(!macSync.updateRoutes(false, null, setOf(headsetA)) && !macSync.isolated(),
                "API 36 host-only A2DP headset keeps normal Android routing");
        check(!macSync.updateRoutes(true, null, setOf(headsetA)) && !macSync.isolated(),
                "API 37 host-only A2DP headset before guest pairing keeps normal routing");

        // Once a supported macOS Bluetooth audio session activates, isolation binds to headset A.
        check(!macSync.updateRoutes(true, headsetA, setOf(headsetA)) && macSync.isolated(),
                "active guest ACL + host A2DP isolates macOS speaker for headset A");
        // Manual macOS Disconnect drops guest ACL while Android keeps physical A2DP on headset A:
        // macOS iDroid Speakers must remain pinned and decoupled (no return to speaker sync).
        check(!macSync.updateRoutes(true, null, setOf(headsetA)) && macSync.isolated(),
                "manual macOS Disconnect with same physical headset A keeps speaker isolated");
        // Direct switch from guest headset A to host-only headset B with NO intervening
        // empty-route callback (e.g. swapped while backgrounded) must immediately clear isolation.
        check(macSync.updateRoutes(true, null, setOf(headsetB)) && !macSync.isolated(),
                "direct switch from guest headset A to host-only headset B clears isolation");
        check(!macSync.updateRoutes(true, null, setOf(headsetB)) && !macSync.isolated(),
                "host-only headset B stays unisolated on subsequent callbacks");
        check(!macSync.updateRoutes(true, null, setOf()) && !macSync.isolated(),
                "disconnecting host-only headset B does not emit spurious return");

        // Concurrent teardown race during replacement from guest headset A to host-only headset B:
        // if Android switches A2DP to B while A's teardown is still finishing, isolation stays
        // bound to A (never inferred from host route B), and clears cleanly once A finishes.
        check(!macSync.updateRoutes(true, headsetA, setOf(headsetA)) && macSync.isolated(),
                "active guest session on headset A before replacement race");
        check(!macSync.updateRoutes(true, headsetA, setOf(headsetB)) && macSync.isolated(),
                "stale active notification for A while host route already moved to B does not bind B");
        check(macSync.updateRoutes(true, null, setOf(headsetB)) && !macSync.isolated(),
                "teardown completion after move to host-only headset B clears isolation");
        check(!macSync.updateRoutes(true, null, setOf(headsetB)) && !macSync.isolated(),
                "delayed callback after teardown never misbinds host-only headset B");

        // Multi-A2DP after guest-only manual Disconnect: A -> A+B retains isolation for A,
        // and disconnecting A to leave B alone clears isolation and returns to speaker sync.
        check(!macSync.updateRoutes(true, headsetA, setOf(headsetA)) && macSync.isolated(),
                "re-entering isolation on headset A for multi-A2DP test");
        check(!macSync.updateRoutes(true, null, setOf(headsetA), headsetA) && macSync.isolated(),
                "manual Disconnect keeps headset A isolated");
        check(!macSync.updateRoutes(true, null, setOf(headsetA, headsetB), headsetA) && macSync.isolated(),
                "connecting second A2DP device B while A remains connected retains isolation");
        check(!macSync.updateRoutes(true, null, setOf(headsetA, headsetB), null) && macSync.isolated(),
                "multi-A2DP with A still present keeps in-memory isolation even without latch arg");
        check(macSync.updateRoutes(true, null, setOf(headsetB), null) && !macSync.isolated(),
                "disconnecting A to leave only host headset B clears isolation");

        // Re-establish guest isolation on headset A, then confirm normal physical disconnect clears it.
        check(!macSync.updateRoutes(true, headsetA, setOf(headsetA)) && macSync.isolated(),
                "re-entering isolation on headset A");
        check(!macSync.updateRoutes(true, null, setOf(headsetA)) && macSync.isolated(),
                "manual Disconnect keeps headset A isolated");
        check(macSync.updateRoutes(true, null, setOf()) && !macSync.isolated(),
                "physical A2DP disconnect ends isolation and returns to speaker sync");
        // A later host-only headset B (never paired to macOS) must again remain unisolated.
        check(!macSync.updateRoutes(true, null, setOf(headsetB)) && !macSync.isolated(),
                "subsequent host-only headset after physical disconnect stays unisolated");
        check(!macSync.updateRoutes(true, null, setOf()) && !macSync.isolated(),
                "clearing subsequent host-only headset does not emit spurious return");

        // Activity recreation while a guest-only manual Disconnect is latched on physical headset A
        // preserves isolation across both single-A2DP and multi-A2DP (A+B), clearing on B alone.
        VolumeSync.MacSpeakerSync recreatedSync = new VolumeSync.MacSpeakerSync();
        check(!recreatedSync.updateRoutes(true, null, setOf(headsetA), headsetA) && recreatedSync.isolated(),
                "latched manual Disconnect restores speaker isolation across recreation for headset A");
        check(!recreatedSync.updateRoutes(true, null, setOf(headsetA, headsetB), headsetA) && recreatedSync.isolated(),
                "recreated Activity retains isolation across multi-A2DP A+B");
        check(recreatedSync.updateRoutes(true, null, setOf(headsetB), null) && !recreatedSync.isolated(),
                "direct switch to headset B after recreation clears restored isolation");

        // Reverse teardown order (physical A2DP removed just before guest ACL stops).
        check(!macSync.updateRoutes(true, headsetA, setOf(headsetA)) && macSync.isolated(),
                "re-entering isolation on reconnect");
        check(!macSync.updateRoutes(true, headsetA, setOf()) && macSync.isolated(),
                "guest ACL still active keeps isolation until BluetoothOutput finishes stopping");
        check(macSync.updateRoutes(true, null, setOf()) && !macSync.isolated(),
                "final guest ACL stop completes return to speaker sync");

        // Prior zero -> non-zero host seed -> immediate return to zero (inside the 500 ms window)
        // must NEVER be discarded as a stale echo.
        long t0 = 10_000L;
        macSync.onSeededAfterTransition(0f, 0.50f, max15, t0);
        check(!macSync.consumeStaleEcho(0f, max15, t0 + 20L),
                "prior-zero, nonzero-seed, immediate return to zero within window is preserved");

        // Immediate mute from a non-zero prior level must also never be swallowed.
        macSync.onSeededAfterTransition(0.75f, 0.50f, max15, t0);
        check(!macSync.consumeStaleEcho(0f, max15, t0 + 50L),
                "immediate mute right after route transition is preserved");
        // Once a real user adjustment arrives, the stale expectation is cleared even if
        // the user later raises volume back to 0.75f within the window.
        check(!macSync.consumeStaleEcho(0.75f, max15, t0 + 100L),
                "later intentional adjustment to prior level is preserved");

        // A single in-flight echo of a non-zero pre-transition speaker level is dropped once.
        macSync.onSeededAfterTransition(0.75f, 0.50f, max15, t0);
        check(macSync.consumeStaleEcho(0.75f, max15, t0 + 50L),
                "single in-flight non-zero pre-transition echo within window is suppressed");
        check(!macSync.consumeStaleEcho(0.75f, max15, t0 + 100L),
                "second update at same level is treated as intentional user change");

        // When no echo arrives (guest applies host seed without echoing back), the stale
        // expectation expires promptly so later selecting the prior non-zero level applies.
        macSync.onSeededAfterTransition(0.75f, 0.50f, max15, t0);
        check(!macSync.consumeStaleEcho(0.75f, max15, t0 + VolumeSync.MacSpeakerSync.STALE_ECHO_WINDOW_MS),
                "selecting prior non-zero level after window expires with no echo is preserved");

        testConcurrentInterleaving(max15, headsetA);
        System.out.println("VolumeSyncTest passed");
    }

    private static final class RecordingPort implements VolumeSync.MacSpeakerSync.VolumePort {
        volatile float hostVolume = 0.5f;
        volatile Runnable onSetPinned;
        volatile Runnable onSendToGuest;
        final List<Integer> hostStepsWritten = Collections.synchronizedList(new ArrayList<Integer>());
        final List<Boolean> pinnedHistory = Collections.synchronizedList(new ArrayList<Boolean>());
        final List<Float> pinnedGains = Collections.synchronizedList(new ArrayList<Float>());
        final List<Float> sentToGuest = Collections.synchronizedList(new ArrayList<Float>());

        @Override public float readHostVolume() { return hostVolume; }
        @Override public void writeHostVolumeStep(int step) { hostStepsWritten.add(step); }
        @Override public void setSpeakerPinned(boolean pinned) {
            pinnedHistory.add(pinned);
            Runnable hook = onSetPinned;
            if (hook != null) {
                onSetPinned = null;
                hook.run();
            }
        }
        @Override public void setPinnedSpeakerVolume(float volume) { pinnedGains.add(volume); }
        @Override public void sendToGuest(float volume) {
            sentToGuest.add(volume);
            Runnable hook = onSendToGuest;
            if (hook != null) {
                onSendToGuest = null;
                hook.run();
            }
        }
        @Override public void recordSentVolume(float volume) {}
    }

    /**
     * Verifies controlled concurrent interleavings between Bluetooth route activation/disconnect
     * and VolumeLink guest volume delivery / host volume polling.
     */
    private static void testConcurrentInterleaving(int max15, String headsetA) {
        try {
            // 1. Activation race: while syncRoutes activates isolation for headset A (paused mid-call
            //    inside setSpeakerPinned(true)), a VolumeLink thread submits a guest volume record
            //    and a poll thread tries to read Android's headset volume. Both must serialize behind
            //    activation: guest volume updates pinned speaker gain only (never STREAM_MUSIC), and
            //    volumePoll never leaks headset STREAM_MUSIC to the guest.
            VolumeSync.MacSpeakerSync sync = new VolumeSync.MacSpeakerSync();
            RecordingPort port = new RecordingPort();
            port.hostVolume = 0.4f;
            sync.onLinkConnected(true, null, setOf(), null, max15, port);
            port.hostStepsWritten.clear();
            port.sentToGuest.clear();
            port.pinnedGains.clear();

            CountDownLatch inActivation = new CountDownLatch(1);
            CountDownLatch finishActivation = new CountDownLatch(1);
            port.onSetPinned = () -> {
                port.hostVolume = 0.9f; // Android STREAM_MUSIC now reflects headset volume
                inActivation.countDown();
                try {
                    if (!finishActivation.await(5, TimeUnit.SECONDS))
                        throw new AssertionError("timed out in activation hook");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread activator = new Thread(() -> {
                try {
                    sync.syncRoutes(true, headsetA, setOf(headsetA), null, max15, 20_000L, port);
                } catch (Throwable t) {
                    err.set(t);
                }
            });
            activator.start();
            check(inActivation.await(5, TimeUnit.SECONDS), "activation entered setSpeakerPinned");

            Thread guestWriter = new Thread(() -> {
                try {
                    sync.onGuestVolume(0.2f, false, max15, 20_010L, port);
                } catch (Throwable t) {
                    err.set(t);
                }
            });
            Thread hostPoller = new Thread(() -> {
                try {
                    sync.pollHostVolume(false, max15, 25_000L, port);
                } catch (Throwable t) {
                    err.set(t);
                }
            });
            guestWriter.start();
            hostPoller.start();
            // Let both threads reach the monitor before releasing activation.
            Thread.sleep(30);
            check(port.hostStepsWritten.isEmpty() && port.sentToGuest.isEmpty(),
                    "guest volume and host poll blocked while activation holds lock");
            finishActivation.countDown();
            activator.join(5000);
            guestWriter.join(5000);
            hostPoller.join(5000);
            check(err.get() == null, "activation interleaving threads succeeded: " + err.get());
            check(sync.isolated(), "isolation active after activation interleaving");
            check(port.hostStepsWritten.isEmpty(),
                    "guest speaker volume arriving during activation never wrote headset STREAM_MUSIC");
            check(port.sentToGuest.isEmpty(),
                    "volumePoll arriving during activation never leaked headset volume to guest");
            check(sync.guestVolume() == 0.2f && !port.pinnedGains.isEmpty()
                    && port.pinnedGains.get(port.pinnedGains.size() - 1) == 0.2f,
                    "guest volume updated pinned speaker gain after activation");

            // 2. Physical disconnect reseeding race: while syncRoutes transitions from isolated back
            //    to built-in speaker (paused inside sendToGuest(0.6f)), a concurrent VolumeLink
            //    thread submits an immediate mute (0f). The immediate mute must run strictly after
            //    the atomic reseed, never be overwritten by it, and drive STREAM_MUSIC to step 0.
            port.hostStepsWritten.clear();
            port.sentToGuest.clear();
            port.pinnedGains.clear();
            port.hostVolume = 0.6f;
            CountDownLatch inReseed = new CountDownLatch(1);
            CountDownLatch finishReseed = new CountDownLatch(1);
            port.onSendToGuest = () -> {
                inReseed.countDown();
                try {
                    if (!finishReseed.await(5, TimeUnit.SECONDS))
                        throw new AssertionError("timed out in reseed hook");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            Thread disconnector = new Thread(() -> {
                try {
                    sync.syncRoutes(true, null, setOf(), null, max15, 30_000L, port);
                } catch (Throwable t) {
                    err.set(t);
                }
            });
            disconnector.start();
            check(inReseed.await(5, TimeUnit.SECONDS), "physical disconnect entered reseed sendToGuest");

            Thread muteWriter = new Thread(() -> {
                try {
                    sync.onGuestVolume(0f, false, max15, 30_010L, port);
                } catch (Throwable t) {
                    err.set(t);
                }
            });
            muteWriter.start();
            Thread.sleep(30);
            check(port.hostStepsWritten.isEmpty(),
                    "immediate mute waits for physical disconnect reseed to finish atomically");
            finishReseed.countDown();
            disconnector.join(5000);
            muteWriter.join(5000);
            check(err.get() == null, "disconnect interleaving threads succeeded: " + err.get());
            check(!sync.isolated(), "isolation cleared after physical disconnect");
            check(sync.guestVolume() == 0f && sync.sentVolume() == 0f,
                    "physical disconnect reseed did not overwrite immediate mute");
            check(port.hostStepsWritten.size() == 1 && port.hostStepsWritten.get(0) == 0,
                    "immediate mute wrote step 0 to Android STREAM_MUSIC after reseed");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }
}
