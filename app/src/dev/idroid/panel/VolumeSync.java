// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Quantization helpers for two-way volume sync between iOS and Android's integer media steps. */
final class VolumeSync {
    private VolumeSync() { }

    /** Nearest Android stream step for a normalized 0..1 volume level. */
    static int toStep(float volume, int maxVolume) {
        if (maxVolume <= 0) return 0;
        int step = Math.round(volume * maxVolume);
        if (step < 0) return 0;
        if (step > maxVolume) return maxVolume;
        return step;
    }

    /** Normalized 0..1 level actually applied to Android after integer step quantization. */
    static float quantize(float volume, int maxVolume) {
        if (maxVolume <= 0) return volume;
        return toStep(volume, maxVolume) / (float) maxVolume;
    }

    /** Whether Android's current normalized level differs from the last sent level by a real step. */
    static boolean hasChanged(float current, float sent, int maxVolume) {
        if (sent < 0) return true;
        if (maxVolume <= 0) return current != sent;
        return Math.abs(current - sent) > 0.55f / maxVolume;
    }

    /**
     * Tracks macOS iDroid Speakers isolation bound to a verified headset address across the
     * guest Bluetooth ACL and Android's physical A2DP route, coordinates guest volume
     * delivery and host media-volume polling under one lock so route transitions cannot race
     * {@code AudioLink} or {@code STREAM_MUSIC} updates, and applies a short-lived one-shot
     * stale-echo filter for non-zero pre-transition speaker levels when returning to unpinned
     * built-in speaker sync.
     */
    static final class MacSpeakerSync {
        /** Host-side audio/volume callbacks invoked while holding the MacSpeakerSync lock. */
        interface VolumePort {
            /** Current Android STREAM_MUSIC normalized volume (0..1), or < 0 if unavailable. */
            float readHostVolume();
            /** Applies a quantized Android STREAM_MUSIC step. */
            void writeHostVolumeStep(int step);
            /** Pins or unpins iDroid Speakers to Android's built-in speaker. */
            void setSpeakerPinned(boolean pinned);
            /** Sets per-track gain (0..1) for pinned iDroid Speakers. */
            void setPinnedSpeakerVolume(float volume);
            /** Persists sentVolume and seeds/updates the guest volume link. */
            void sendToGuest(float volume);
            /** Persists sentVolume without sending back to the guest. */
            void recordSentVolume(float volume);
        }

        /**
         * Bound on how long an already in-flight non-zero pre-transition guest volume packet
         * may be suppressed after reseeding macOS Speaker. Because guest/audio/idroid_audio.c
         * applies host seeds without reporting them back, any pending expectation expires
         * promptly, and zero-volume / mute records are never suppressed.
         */
        static final long STALE_ECHO_WINDOW_MS = 500L;
        /** Guard window after a guest volume write before polling Android's stream again. */
        static final long GUEST_LANDING_MS = 1500L;

        private String activeGuestAddress;
        private String isolatedAddress;
        private final java.util.Set<String> hostA2dpAddresses = new java.util.HashSet<>();
        private float expectedStaleLevel = -1f;
        private long staleExpiresAtMs;
        private float guestVolume = -1f;
        private float sentVolume = -1f;
        private long guestAtMs;
        private boolean linkDecided;
        private boolean muteReplay;

        private static String normalizeAddress(String address) {
            if (address == null || address.isEmpty()) return null;
            return address.toUpperCase(java.util.Locale.ROOT);
        }

        synchronized boolean isolated() {
            return activeGuestAddress != null
                    || (isolatedAddress != null && hostA2dpAddresses.contains(isolatedAddress));
        }

        synchronized void setInitialSentVolume(float volume) {
            sentVolume = volume;
        }

        synchronized void resetLink() {
            linkDecided = false;
        }

        synchronized float guestVolume() {
            return guestVolume;
        }

        synchronized float sentVolume() {
            return sentVolume;
        }

        /**
         * Updates guest ACL and physical Android A2DP route states from one atomic snapshot,
         * binding speaker isolation strictly to a verified guest headset address (never inferred
         * from Android's current host A2DP route). Isolation stays latched across a guest-only
         * disconnect for as long as that verified headset remains among Android's connected A2DP
         * outputs (including multi-A2DP configurations), and clears immediately once that
         * headset disconnects or is replaced by a different host-only headset.
         * Returns true only when isolation transitions from true to false.
         */
        synchronized boolean updateRoutes(boolean supported, String activeGuestAddr,
                                          java.util.Collection<String> hostA2dpAddrs) {
            return updateRoutes(supported, activeGuestAddr, hostA2dpAddrs, null);
        }

        synchronized boolean updateRoutes(boolean supported, String activeGuestAddr,
                                          java.util.Collection<String> hostA2dpAddrs,
                                          String latchedDisconnectAddr) {
            boolean wasIsolated = isolated();
            hostA2dpAddresses.clear();
            if (!supported) {
                activeGuestAddress = null;
                isolatedAddress = null;
            } else {
                if (hostA2dpAddrs != null) {
                    for (String addr : hostA2dpAddrs) {
                        String norm = normalizeAddress(addr);
                        if (norm != null) hostA2dpAddresses.add(norm);
                    }
                }
                String normGuest = normalizeAddress(activeGuestAddr);
                String normLatched = normalizeAddress(latchedDisconnectAddr);
                activeGuestAddress = normGuest;
                if (normGuest != null) {
                    isolatedAddress = normGuest;
                } else if (normLatched != null && hostA2dpAddresses.contains(normLatched)) {
                    isolatedAddress = normLatched;
                } else if (isolatedAddress != null && !hostA2dpAddresses.contains(isolatedAddress)) {
                    // The isolated headset disconnected or was replaced by another headset.
                    isolatedAddress = null;
                }
            }
            boolean nowIsolated = isolated();
            if (nowIsolated) clearStaleExpectation();
            return wasIsolated && !nowIsolated;
        }

        /**
         * Atomically updates route isolation, pins/unpins {@code AudioLink}, and reseeds macOS
         * Speaker from Android's live speaker volume upon returning from isolation.
         */
        synchronized void syncRoutes(boolean supported, String activeGuestAddr,
                                     java.util.Collection<String> hostA2dpAddrs,
                                     String latchedDisconnectAddr, int maxVolume,
                                     long nowMs, VolumePort port) {
            boolean returnedToSpeaker = updateRoutes(
                    supported, activeGuestAddr, hostA2dpAddrs, latchedDisconnectAddr);
            boolean nowIsolated = isolated();
            port.setSpeakerPinned(nowIsolated);
            if (nowIsolated && guestVolume >= 0f) port.setPinnedSpeakerVolume(guestVolume);
            if (returnedToSpeaker && maxVolume > 0) {
                float cur = port.readHostVolume();
                if (cur >= 0f) {
                    float priorGuest = guestVolume;
                    onSeededAfterTransition(priorGuest, cur, maxVolume, nowMs);
                    sentVolume = cur;
                    guestVolume = cur;
                    muteReplay = true;
                    port.sendToGuest(cur);
                }
            }
        }

        /**
         * Atomically initializes macOS volume sync when {@code VolumeLink} connects.
         */
        synchronized void onLinkConnected(boolean supported, String activeGuestAddr,
                                          java.util.Collection<String> hostA2dpAddrs,
                                          String latchedDisconnectAddr, int maxVolume,
                                          VolumePort port) {
            updateRoutes(supported, activeGuestAddr, hostA2dpAddrs, latchedDisconnectAddr);
            boolean nowIsolated = isolated();
            port.setSpeakerPinned(nowIsolated);
            if (nowIsolated) {
                if (guestVolume >= 0f) port.setPinnedSpeakerVolume(guestVolume);
                muteReplay = false;
                linkDecided = true;
                return;
            }
            clearStaleExpectation();
            float cur = maxVolume > 0 ? port.readHostVolume() : -1f;
            if (cur >= 0f) {
                sentVolume = cur;
                muteReplay = true;
                guestVolume = cur;
                port.setPinnedSpeakerVolume(cur);
                port.sendToGuest(cur);
            }
            linkDecided = true;
        }

        /**
         * Atomically evaluates a macOS guest volume record against live speaker isolation and
         * applies the resulting pinned-speaker gain or Android {@code STREAM_MUSIC} update.
         */
        synchronized void onGuestVolume(float volume, boolean replay, int maxVolume,
                                        long nowMs, VolumePort port) {
            if (replay) {
                if (muteReplay) {
                    muteReplay = false;
                    clearStaleExpectation();
                    return;
                }
            } else if (muteReplay) {
                muteReplay = false;
            }
            if (isolated()) {
                // While a macOS Bluetooth audio session (or its latched manual Disconnect)
                // is active, VolumeLink only drives iDroid Speakers and never touches bt_a2dp.
                guestVolume = volume;
                port.setPinnedSpeakerVolume(volume);
                return;
            }
            if (!replay && consumeStaleEcho(volume, maxVolume, nowMs)) {
                return;
            }
            guestVolume = volume;
            port.setPinnedSpeakerVolume(volume);
            guestAtMs = nowMs;
            float applied = quantize(volume, maxVolume);
            sentVolume = applied;
            port.recordSentVolume(applied);
            if (linkDecided && maxVolume > 0) {
                port.writeHostVolumeStep(toStep(volume, maxVolume));
            }
        }

        /**
         * Atomically polls Android's {@code STREAM_MUSIC} for macOS only while unisolated so
         * headset volume cannot leak into {@code iDroid Speakers} across route activation.
         */
        synchronized void pollHostVolume(boolean hidden, int maxVolume, long nowMs, VolumePort port) {
            if (isolated() || !linkDecided || hidden || maxVolume <= 0) return;
            float cur = port.readHostVolume();
            if (cur < 0f) return;
            boolean landing = nowMs - guestAtMs < GUEST_LANDING_MS;
            if (!landing && hasChanged(cur, sentVolume, maxVolume)) {
                sentVolume = cur;
                guestVolume = cur;
                port.sendToGuest(cur);
            }
        }

        /**
         * Records a single identifiable non-zero pre-transition speaker level that may still
         * be in flight when macOS Speaker is seeded with Android's live speaker volume,
         * expiring after {@link #STALE_ECHO_WINDOW_MS}. Zero-volume / mute records are never
         * armed or suppressed so an immediate mute or return to zero always applies.
         */
        synchronized void onSeededAfterTransition(float priorGuestLevel, float seedLevel,
                                                  int maxVolume, long nowMs) {
            if (priorGuestLevel > 0f && toStep(priorGuestLevel, maxVolume) > 0
                    && hasChanged(priorGuestLevel, seedLevel, maxVolume)) {
                expectedStaleLevel = priorGuestLevel;
                staleExpiresAtMs = nowMs + STALE_ECHO_WINDOW_MS;
            } else {
                clearStaleExpectation();
            }
        }

        synchronized void clearStaleExpectation() {
            expectedStaleLevel = -1f;
            staleExpiresAtMs = 0L;
        }

        /**
         * Consumes a single exact-match non-zero pre-transition stale echo within the
         * transition window. Intentional zero-volume / mute records, expired windows, and
         * non-matching updates always clear the expectation and return false.
         */
        synchronized boolean consumeStaleEcho(float guestLevel, int maxVolume, long nowMs) {
            if (expectedStaleLevel < 0f) return false;
            float stale = expectedStaleLevel;
            long expiresAt = staleExpiresAtMs;
            clearStaleExpectation();
            if (nowMs >= expiresAt) return false;
            if (guestLevel <= 0f || toStep(guestLevel, maxVolume) == 0) return false;
            return !hasChanged(guestLevel, stale, maxVolume);
        }
    }
}
