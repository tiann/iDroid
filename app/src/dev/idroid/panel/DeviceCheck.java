// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayList;
import java.util.List;

/**
 * The GPU check's answer in words: what this device's driver does not report, and the facts
 * behind the check, as one text a user can copy. The graphics runtime refuses a device with a
 * line of its own ("the device is below the runtime's floor: it lacks <features>"), which the
 * probe leaves in gpu-probe.log (Gpu.probe); the names are read from there and never guessed,
 * and a name this does not know is passed on as the runtime wrote it.
 *
 * Nothing here measures a device: Setup's checks and the probe do, and this only says what
 * they found. Its text is English, as device.txt is, so that a copied report reads the same
 * wherever it is posted.
 */
final class DeviceCheck {
    private static final String LACKS = "it lacks";
    /** What a host says once the library has taken the device: the probe's success, per attempt. */
    private static final String LISTENING = "gpu-host: listening on";

    private DeviceCheck() { }

    /**
     * The features a floor refusal names, in the runtime's own words, or null where the line
     * is not one. The message ends at the parenthesis it opened after the GPU's name, which can
     * itself hold one ("Adreno (TM) 740"), so the last one on the line closes it.
     */
    static List<String> features(String line) {
        int at = line.indexOf(LACKS);
        if (at < 0 || !line.contains("below the runtime")) return null;
        return split(line.substring(at + LACKS.length()));
    }

    private static List<String> split(String list) {
        // The list ends at the parenthesis that closes it. A refusal line can carry a later
        // one of its own ("); refused (rt-refused-no-device)"), which is not a feature.
        int end = list.indexOf(')');
        if (end >= 0) list = list.substring(0, end);
        List<String> names = new ArrayList<>();
        for (String name : list.split(";")) {
            name = name.trim();
            while (name.endsWith(".") || name.endsWith(","))
                name = name.substring(0, name.length() - 1).trim();
            if (!name.isEmpty()) names.add(name);
        }
        return names;
    }

    /** A feature the floor asks for, in the order the reason speaks in, and the runtime's name for it. */
    enum Need {
        /** A buffer's address is its device address, which the translator's shaders compute in 64 bits. */
        SHADER_INT64("shaderInt64"),
        /** A vertex function's [[render_target_array_index]], stored to Layer in every pass. */
        OUTPUT_LAYER("shaderOutputLayer"),
        /** A vertex function's [[viewport_array_index]]. */
        VIEWPORT_INDEX("shaderOutputViewportIndex"),
        /** A point's size set from a tessellation or geometry shader. */
        GEOMETRY_POINT_SIZE("shaderTessellationAndGeometryPointSize"),
        /** A storage buffer's 8-bit values, read in a shader. */
        STORAGE_BUFFER_8BIT("storageBuffer8BitAccess"),
        /** A descriptor the shader never binds, read as an empty one. */
        NULL_DESCRIPTOR("nullDescriptor"),
        /** A name this does not know: said as the runtime said it. */
        OTHER("");

        final String feature;

        Need(String feature) {
            this.feature = feature;
        }
    }

    /** What one probe's refusals name: the features missing from every attempt, and the one to speak of. */
    static final class Missing {
        /** The names, in the runtime's order, of the features no attempt of the probe had. */
        final List<String> names;
        /** The first of {@link Need} among them: the one the reason opens with. */
        final Need primary;

        Missing(List<String> names, Need primary) {
            this.names = names;
            this.primary = primary;
        }
    }

    /**
     * What the probe's refusals name, or null where the log holds no refusal to go by: a GPU
     * that answered, a check that did not finish, or refusals that do not agree.
     *
     * A refusal is per attempt, and the app tries the device's own driver and the drivers it
     * carries, so a feature one attempt lacks may be another's: what counts is what all of them
     * lack. Where they share nothing, naming one driver's features would say the device lacks
     * what another driver has, so nothing is said and the log stays what says it. A message the
     * runtime wrapped over lines is joined first.
     */
    static Missing missing(List<String> log) {
        if (took(log)) return null;
        List<List<String>> refusals = new ArrayList<>();
        List<String> current = null;
        for (String line : log) {
            List<String> named = features(line);
            if (named != null) {
                current = named;
                refusals.add(current);
            } else if (current != null && continues(line)) {
                current.addAll(split(line));
            } else {
                current = null;
            }
        }
        if (refusals.isEmpty()) return null;
        List<String> names = new ArrayList<>(refusals.get(0));
        for (List<String> refusal : refusals.subList(1, refusals.size())) names.retainAll(refusal);
        if (names.isEmpty()) return null;
        return new Missing(names, primary(names));
    }

    /** Whether the probe's last attempt took the device: a later attempt ends the probe taken. */
    private static boolean took(List<String> log) {
        for (int i = log.size() - 1; i >= 0; i--) {
            String line = log.get(i);
            if (line.contains(LISTENING)) return true;
            if (features(line) != null) return false;
        }
        return false;
    }

    /** The rest of a message the runtime wrapped: a feature list, not a line of the host's own. */
    private static boolean continues(String line) {
        return !line.startsWith("gpu-host:") && !line.startsWith("vulkan_adapt:")
                && !line.startsWith("libidroid_vulkan:")
                && (line.contains(";") || line.startsWith("VK_") || line.startsWith("Vk")
                    || line.startsWith("the "));
    }

    private static Need primary(List<String> names) {
        for (Need need : Need.values())
            for (String name : names)
                if (is(need, name)) return need;
        return Need.OTHER;
    }

    /** Whether a name the runtime wrote is this feature's: "VkPhysicalDeviceFeatures.shaderInt64" or "VK_EXT_calibrated_timestamps". */
    static boolean is(Need need, String name) {
        return !need.feature.isEmpty()
                && (name.equals(need.feature) || name.endsWith("." + need.feature));
    }

    /**
     * The check as one text to copy: the facts device.txt lists, then the GPU's verdict, the
     * reason in words and the names the runtime wrote. `gpu` and `reason` are the guide's own
     * words, translated and in this device's; `missing` is null where the check found no refusal
     * to explain, and then the probe's own `detail` is what the copy carries instead, as it was
     * before, because that is the only account of a check that did not finish.
     */
    static String report(String facts, String gpu, String reason, Missing missing, String detail) {
        StringBuilder s = new StringBuilder(facts);
        if (s.length() > 0 && s.charAt(s.length() - 1) != '\n') s.append('\n');
        s.append("- GPU: ").append(one(gpu)).append('\n');
        if (reason != null && !reason.isEmpty())
            s.append("- GPU reason: ").append(one(reason)).append('\n');
        if (missing != null && !missing.names.isEmpty())
            s.append("- GPU missing: ").append(join(missing.names)).append('\n');
        if ((reason == null || reason.isEmpty()) && detail != null && !detail.isEmpty()) {
            s.append("- GPU detail:\n");
            for (String line : detail.split("\n"))
                if (!line.trim().isEmpty()) s.append(line.trim()).append('\n');
        }
        return s.toString();
    }

    /**
     * The probe's last attempt as device.txt's line, or "" where its log says nothing about one:
     * what the issue triage reads first. A refusal the probe ended on is the device's; a probe
     * that took the device afterwards is a pass.
     */
    static String summary(List<String> log) {
        // The last attempt speaks: an earlier one that listened is not the probe's answer.
        if (took(log.subList(lastAttempt(log), log.size()))) return "- GPU check: passed\n";
        List<String> last = lastNames(log);
        if (last != null) return "- GPU check: refused, missing " + join(last) + "\n";
        return "";
    }

    /** Where the probe's last attempt begins: each attempt announces itself before its host runs. */
    private static int lastAttempt(List<String> log) {
        for (int i = log.size() - 1; i >= 0; i--)
            if (log.get(i).startsWith("gpu-probe: attempt")) return i;
        // A log from a build that did not announce its attempts: the host names its driver.
        for (int i = log.size() - 1; i >= 0; i--)
            if (log.get(i).startsWith("gpu-host: Vulkan through")) return i;
        return 0;
    }

    /**
     * The features the last attempt's refusals name, in the order it names them, or null where
     * the last attempt refused nothing: an attempt that did not finish says nothing about the
     * device, and an earlier attempt's refusal is not its answer.
     */
    private static List<String> lastNames(List<String> log) {
        List<String> names = null;
        List<String> current = null;
        for (int i = lastAttempt(log); i < log.size(); i++) {
            String line = log.get(i);
            List<String> named = features(line);
            if (named != null) {
                current = named;
                if (names == null) names = new ArrayList<>();
                for (String name : named)
                    if (!names.contains(name)) names.add(name);
            } else if (current != null && continues(line)) {
                for (String name : split(line))
                    if (!names.contains(name)) names.add(name);
            } else {
                current = null;
            }
        }
        return names;
    }

    private static String join(List<String> names) {
        StringBuilder s = new StringBuilder();
        for (String name : names)
            s.append(s.length() == 0 ? "" : "; ").append(name);
        return s.toString();
    }

    /** One line, for a report whose lines are its fields. */
    private static String one(String text) {
        StringBuilder s = new StringBuilder();
        for (String word : text.split("\\s+"))
            if (!word.isEmpty()) s.append(s.length() == 0 ? "" : " ").append(word);
        return s.toString();
    }
}
