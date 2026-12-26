// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;

/** One watch of the guest's reboot marker. A new panel can watch the same boot. */
final class PackageReboot {
    static final String NAME = "reboot-request";
    private final File marker;
    private final int boot;
    private boolean retired;

    PackageReboot(File directory, int generation) {
        marker = new File(directory, NAME);
        boot = generation;
    }

    boolean pending() { return marker.isFile(); }

    synchronized void retire() { retired = true; }

    // Called with reboot admission and the boot lock. Serialize only the
    // claim with retirement, never hold the panel lock while restarting.
    synchronized boolean claim(int current) {
        return !retired && boot == current && marker.delete();
    }
}
