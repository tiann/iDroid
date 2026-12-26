// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** Which driver is tried first, from what the last boot recorded and what its log says. */
final class GpuDriverOrder {
    private GpuDriverOrder() {}

    /** The record's name for Turnip, the driver a phone's package carries. */
    static final String TURNIP = "turnip";

    /**
     * Whether the driver the package carries goes before the device's own.
     *
     * <p>The device's own driver goes first on a first boot, and again after a change that gives
     * a new stamp (an app update, a system update or another driver mode), so that a working
     * system driver is not passed over. Two things put the packaged driver ahead of it: the SoC
     * the package prefers Turnip on, and the driver that last took the device. The third is a
     * floor refusal recorded for this stamp: the device's own driver could not take this device
     * on an earlier boot, and the boot after an update would spend its first attempt on the same
     * refusal, which is the one attempt a phone without a working system driver cannot spare.
     */
    static boolean preferBundled(boolean stamped, String recorded, boolean socPrefers,
                                 boolean floorRecorded) {
        if (socPrefers && !stamped) return true;
        if (stamped && TURNIP.equals(recorded)) return true;
        // A refusal is about the device and its driver, not about a winner: it still holds after
        // an update, which is when the order would otherwise go back to the system driver.
        return floorRecorded && !stamped;
    }

    /**
     * Whether a recorded floor refusal still applies. It is written with the system build and the
     * host binary that judges the floor, so a new system build or a new host binary makes it
     * stale and the device's own driver is tried again before being passed over. An app update
     * that leaves the host alone keeps it, and that update is the one the record exists for.
     */
    static boolean floorRefusedBefore(String key, java.util.List<String> record) {
        return key != null && record != null && !record.isEmpty() && key.equals(record.get(0));
    }

    /**
     * Whether a probe is the evidence worth recording: the runtime's floor refused the device's
     * own driver, and the packaged Turnip took the device after it. A Turnip that was tried
     * first proves nothing about the system driver, and PanVK taking the device is a different
     * reason to prefer it.
     */
    static boolean recordFloor(String firstRefused, String took) {
        return "system".equals(firstRefused) && TURNIP.equals(took);
    }
}
