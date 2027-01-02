// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.List;

/**
 * One sentence saying why the GPU check refused this device, taken from the probe's own log.
 *
 * The setup screen shows the probe's log lines as they are; they name the driver that was loaded
 * and what it answered, but a reader has to know the runtime to tell a driver that found no
 * graphics device from one below the floor. This turns those lines into the sentence the report
 * should start with: which GPU, why it was refused, and what the device does instead.
 *
 * Nothing here chooses a driver or changes an attempt: it only reads what the probe recorded.
 */
final class GpuRefusal {
    private GpuRefusal() {}

    /** The driver file the host loaded last, as its library name, or null when none was named. */
    static String driver(List<String> lines) {
        String found = null;
        for (String line : lines) {
            int at = line.indexOf("libidroid_vulkan: the driver ");
            if (at < 0) continue;
            String path = line.substring(at + "libidroid_vulkan: the driver ".length()).trim();
            int slash = path.lastIndexOf('/');
            if (slash >= 0) path = path.substring(slash + 1);
            if (!path.isEmpty()) found = path;
        }
        return found;
    }

    /** Why the last driver that spoke was refused, in the words of the log, or null. */
    static String refusal(List<String> lines) {
        boolean noDevice = false;
        String refused = null;
        String floor = null;
        for (String line : lines) {
            if (line.contains("no graphics device")) noDevice = true;
            int at = line.indexOf("refused it (");
            if (at >= 0) {
                int close = line.indexOf(')', at + "refused it (".length());
                refused = close > at ? line.substring(at + "refused it (".length(), close).trim() : null;
            }
            int below = line.indexOf("the device is below the runtime floor: it lacks");
            if (below >= 0) floor = line.substring(below).trim();
            else if (line.contains("the device is below the runtime's floor: it lacks")) {
                int other = line.indexOf("the device is below the runtime's floor: it lacks");
                floor = line.substring(other).trim();
            }
        }
        if (refused != null && !refused.isEmpty()) return refused;
        if (floor != null) return floor;
        if (noDevice) return "the driver found no graphics device";
        return null;
    }

    /**
     * The GPU's own name, as the host recorded it when a driver enumerated a device
     * ({@code vulkan_adapt: Mali-G715: Vulkan 1.3.0, shown as 1.3}), or null when no driver
     * got that far.
     */
    static String device(List<String> lines) {
        String found = null;
        for (String line : lines) {
            int prefix = line.indexOf("vulkan_adapt: ");
            if (prefix < 0) continue;
            String head = line.substring(prefix + "vulkan_adapt: ".length());
            int cut = head.indexOf(": Vulkan ");
            if (cut <= 0) continue;
            // The host's own format is "<device name>: Vulkan 1.3.0, shown as 1.3"; the
            // adapter's "on: Vulkan 1.1 and 1.2 devices are shown as 1.3" is not a name.
            String version = head.substring(cut + ": Vulkan ".length()).trim();
            if (!version.matches("\\d+\\.\\d+\\.\\d+, shown as 1\\.3")) continue;
            found = head.substring(0, cut).trim();
        }
        return found;
    }

    /**
     * A device name as the host printed it, with its parentheses closed: a name cut short or
     * carrying one parenthesis ("Adreno (TM") would otherwise leave the sentence unbalanced.
     */
    static String balanced(String name) {
        int open = 0;
        int close = 0;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '(') open++;
            else if (c == ')') close++;
        }
        StringBuilder out = new StringBuilder(name);
        for (int i = close; i < open; i++) out.append(')');
        if (close > open) {
            // Drop the extra closers, keeping the name's own text.
            out.setLength(0);
            int drop = close - open;
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (c == ')' && drop > 0) { drop--; continue; }
                out.append(c);
            }
        }
        return out.toString().trim();
    }

    /**
     * Does the screen in front of the guest offer to draw on the processor? It does while CPU
     * rendering has not been allowed, and never on visionOS, where the setup says a GPU is
     * required instead and there is nothing to choose.
     */
    static boolean offersCpu(boolean cpuAllowed, boolean visionOs) {
        return !cpuAllowed && !visionOs;
    }

    /**
     * The sentence to show above the probe's log, or null when the log does not say enough to
     * name a reason (the caller keeps the plain refusal message then).
     */
    static String reason(String soc, List<String> lines, boolean cpuOffered) {
        String why = refusal(lines);
        if (why == null) return null;
        String loaded = driver(lines);
        String gpu = device(lines);
        String chip = soc == null ? "" : soc.trim();
        StringBuilder out = new StringBuilder();
        if (gpu != null && !gpu.isEmpty()) {
            out.append("This device's GPU, ").append(balanced(gpu)).append(", cannot draw for iOS: ").append(why);
        } else if (!chip.isEmpty()) {
            // No driver enumerated a device, so the log cannot name the GPU: name the chip.
            out.append("This device, ").append(balanced(chip)).append(", cannot draw for iOS on its GPU: ").append(why);
        } else {
            out.append("This device cannot draw for iOS on its GPU: ").append(why);
        }
        if (loaded != null) out.append(". The driver loaded was ").append(loaded);
        // Drawing on the processor is a choice the setup offers and waits for, not something
        // that has already happened: say it only on the screen that offers it. When the choice
        // is already made, Setup shows no way to make it again, and this sentence would name a
        // choice the screen does not offer.
        if (cpuOffered)
            out.append(". iOS can draw on the processor instead, which is slower, and Setup waits for that choice.");
        return out.toString();
    }
}
