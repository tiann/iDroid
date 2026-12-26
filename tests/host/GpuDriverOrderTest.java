// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

public final class GpuDriverOrderTest {
    private static void expect(boolean want, boolean stamped, String recorded, boolean socPrefers,
                               boolean floorRefused, String what) {
        boolean got = GpuDriverOrder.preferBundled(stamped, recorded, socPrefers, floorRefused);
        if (got != want)
            throw new AssertionError(what + ": stamped=" + stamped + " recorded=" + recorded
                    + " soc=" + socPrefers + " refused=" + floorRefused + " gave " + got);
    }

    private static void floor(String key, java.util.List<String> record, boolean want, String what) {
        boolean got = GpuDriverOrder.floorRefusedBefore(key, record);
        if (got != want) throw new AssertionError(what + ": key=" + key + " record=" + record
                + " gave " + got);
    }

    /** The order one boot sees: the winner record as the last boot wrote it, and the floor record. */
    private static boolean order(String stamp, String winner, String winnerStamp, String floorKey,
                                 String floorRecord) {
        java.util.List<String> rec = winner == null ? java.util.Collections.emptyList()
                : java.util.Arrays.asList(winner, winnerStamp);
        java.util.List<String> fl = floorRecord == null ? java.util.Collections.emptyList()
                : java.util.Collections.singletonList(floorRecord);
        boolean stamped = rec.size() >= 2 && stamp.equals(rec.get(1));
        return GpuDriverOrder.preferBundled(stamped, winner == null ? "" : winner, false,
                GpuDriverOrder.floorRefusedBefore(floorKey, fl));
    }

    private static void boot(boolean want, String stamp, String winner, String winnerStamp,
                             String floorKey, String floorRecord, String what) {
        boolean got = order(stamp, winner, winnerStamp, floorKey, floorRecord);
        if (got != want) throw new AssertionError(what + ": stamp=" + stamp + " winner=" + winner
                + "@" + winnerStamp + " key=" + floorKey + " record=" + floorRecord + " gave " + got);
    }

    private static void record(String refused, String took, boolean want, String what) {
        boolean got = GpuDriverOrder.recordFloor(refused, took);
        if (got != want)
            throw new AssertionError(what + ": refused=" + refused + " took=" + took + " gave " + got);
    }

    public static void main(String[] args) {
        // No record for this stamp: the device's own driver first, as ever.
        expect(false, false, "", false, false, "a fresh stamp");
        expect(false, false, "system", false, false, "a fresh stamp after the system driver won");
        expect(false, true, "system", false, false, "the system driver that took the device");
        // The SoC the package prefers Turnip on keeps its precedence, record or not.
        expect(true, false, "", true, false, "the preferred SoC");
        expect(false, true, "system", true, false,
                "the preferred SoC with a record of the system driver");
        // The driver that last took the device goes first.
        expect(true, true, "turnip", false, false, "Turnip that took the device");
        expect(true, true, "turnip", true, false, "Turnip that took the device, preferred SoC");
        // A floor refusal costs the next boot its first attempt: the packaged driver goes first,
        // including after an update, which gives a new stamp and no record of a winner.
        expect(true, false, "", false, true, "a recorded floor refusal");
        expect(false, true, "system", false, true, "a floor refusal with the system driver's record");

        // The record speaks for the system build and host binary it was written under.
        floor("fp1 host1", java.util.Arrays.asList("fp1 host1"), true, "its own key");
        floor("fp1 host2", java.util.Arrays.asList("fp1 host1"), false, "a new host binary");
        floor("fp2 host1", java.util.Arrays.asList("fp1 host1"), false, "a new system build");
        floor("fp1 host1", java.util.Collections.emptyList(), false, "no record at all");
        floor("fp1 host1", null, false, "no file");

        // What a probe records: the floor refused the device's own driver, and Turnip took the
        // device after it. A Turnip tried first proves nothing about the system driver.
        record("system", "turnip", true, "the system driver refused, Turnip took the device");
        record(null, "turnip", false, "Turnip took the device without a refusal before it");
        record("turnip", "turnip", false, "Turnip was tried first");
        record("system", "system", false, "the system driver took the device");
        record("system", "panvk", false, "PanVK took the device");

        // The sequence a phone without a working system driver goes through, with the records the
        // app writes: the probe refuses the system driver and Turnip takes the device, later boots
        // remember Turnip, an app update that leaves the host binary alone still puts Turnip first
        // (which is the attempt the record saves), and a new host binary or a new system build
        // drops the refusal so the device's own driver is tried again.
        record("system", "turnip", true, "the probe's evidence");
        String same = "fp1 host1 runtime1", host2 = "fp1 host2 runtime1",
                runtime2 = "fp1 host1 runtime2", system2 = "fp2 host1 runtime1";
        boot(false, "stamp1", null, null, same, null, "a first install with no refusal");
        boot(true, "stamp1", "turnip", "stamp1", same, same, "the boot that remembered Turnip");
        boot(true, "stamp1", "turnip", "stamp1", same, same, "a later boot of the same install");
        boot(true, "stamp2", "turnip", "stamp1", same, same,
                "an app update that leaves the host and its library alone");
        boot(false, "stamp2", "turnip", "stamp1", host2, same, "an app update that changes the host");
        boot(false, "stamp2", "turnip", "stamp1", runtime2, same,
                "an app update that changes the Vulkan library");
        boot(false, "stamp2", "turnip", "stamp1", system2, same, "a system update");
        boot(false, "stamp2", "turnip", "stamp1", null, same, "no identity to read");

        System.out.println("GpuDriverOrderTest passed");
    }
}
