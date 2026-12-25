// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Pure decisions shared by the setup guide and its host-side tests. */
final class SetupRules {
    private SetupRules() {}

    /** Whether the GPU verdict keeps the guide from going on without explicit CPU consent. */
    static boolean gpuBlocked(boolean cpuRendering, boolean cpuAllowed) {
        return cpuRendering && !cpuAllowed;
    }

    /**
     * Whether the GPU page permits forward navigation. A Retry or another command on the page
     * is not forward navigation; {@code appAction} marks a Next button that starts the app.
     */
    static boolean gpuCanAdvance(boolean resultKnown, boolean cpuRendering,
                                 boolean cpuAllowed, boolean appAction) {
        return resultKnown && !appAction && !gpuBlocked(cpuRendering, cpuAllowed);
    }

    /**
     * Whether the firmware step must redirect to the GPU step before showing firmware
     * actions. A missing verdict (null) still requires the check.
     */
    static boolean firmwareNeedsGpu(boolean cleaning, boolean running, boolean installed,
                                    boolean cpuAllowed, Boolean cpuRendering) {
        return !cleaning && !running && !installed && !cpuAllowed
                && !Boolean.FALSE.equals(cpuRendering);
    }

    /** The progress bar's percentage for a zero-based step index, 0 at the first step. */
    static int progressPercent(int index, int count) {
        int last = count - 1;
        if (index <= 0 || last <= 0) return 0;
        if (index > last) index = last;
        return Math.round(index * 100f / last);
    }
}
