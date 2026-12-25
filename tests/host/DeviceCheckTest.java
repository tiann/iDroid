// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class DeviceCheckTest {
    /** The Adreno 740's refusal, as docs/gpu/adreno-740-turnip.md quotes it. */
    private static final String ADRENO_740 = "metal2vulkan-runtime refused it (Adreno (TM) 740: the device"
            + " is below the runtime's floor: it lacks VK_EXT_calibrated_timestamps;"
            + " VkPhysicalDeviceFeatures.shaderInt64;"
            + " VkPhysicalDeviceFeatures.shaderTessellationAndGeometryPointSize;"
            + " VkPhysicalDeviceVulkan12Features.shaderOutputLayer;"
            + " VkPhysicalDeviceVulkan12Features.shaderOutputViewportIndex;"
            + " the calibrateable time domain VK_TIME_DOMAIN_DEVICE_EXT)";

    private static void features(String line, String... expected) {
        List<String> actual = DeviceCheck.features(line);
        List<String> want = Arrays.asList(expected);
        if (!want.equals(actual)) throw new AssertionError(want + " != " + actual);
    }

    private static void noFeatures(String line) {
        if (DeviceCheck.features(line) != null) throw new AssertionError("not a refusal: " + line);
    }

    private static void missing(List<String> log, List<String> names, DeviceCheck.Need primary) {
        DeviceCheck.Missing actual = DeviceCheck.missing(log);
        if (actual == null) throw new AssertionError("no refusal found in " + log);
        if (!names.equals(actual.names)) throw new AssertionError(names + " != " + actual.names);
        if (primary != actual.primary) throw new AssertionError(primary + " != " + actual.primary);
    }

    /** No reason to give: no refusal, refusals that disagree, or a probe that took the device after one. */
    private static void unexplained(List<String> log) {
        if (DeviceCheck.missing(log) != null) throw new AssertionError("unexpected reason from " + log);
    }

    private static void report(String facts, String gpu, String reason, DeviceCheck.Missing missing,
            String detail, String expected) {
        String actual = DeviceCheck.report(facts, gpu, reason, missing, detail);
        if (!expected.equals(actual)) throw new AssertionError("report:\n" + expected + "\n!=\n" + actual);
    }

    private static void summary(List<String> log, String expected) {
        String actual = DeviceCheck.summary(log);
        if (!expected.equals(actual)) throw new AssertionError(expected + " != " + actual);
    }

    public static void main(String[] args) {
        // The names are the runtime's own, in its order, and the message's closing parenthesis
        // goes, as does the one that is part of the GPU's name.
        features(ADRENO_740,
                "VK_EXT_calibrated_timestamps",
                "VkPhysicalDeviceFeatures.shaderInt64",
                "VkPhysicalDeviceFeatures.shaderTessellationAndGeometryPointSize",
                "VkPhysicalDeviceVulkan12Features.shaderOutputLayer",
                "VkPhysicalDeviceVulkan12Features.shaderOutputViewportIndex",
                "the calibrateable time domain VK_TIME_DOMAIN_DEVICE_EXT");
        // The runtime has both wordings, and a message that was not closed.
        features("the device is below the runtime floor: it lacks VK_KHR_swapchain; shaderInt64",
                "VK_KHR_swapchain", "shaderInt64");
        // A period the sentence put at the end is not part of a name.
        features("the device is below the runtime's floor: it lacks VkPhysicalDeviceFeatures.shaderInt64.)",
                "VkPhysicalDeviceFeatures.shaderInt64");
        // Lines of the host's own are not refusals.
        noFeatures("gpu-host: listening on @dev.idroid.panel.gpu-probe.0123456789");
        noFeatures("vulkan_adapt: shaderInt64 reported for the driver");
        noFeatures("the device is below the runtime's floor");

        // What no attempt had is what the device lacks: the first attempt's calibrated
        // timestamps are the second's too, but its shaderInt64 is not.
        missing(Arrays.asList(
                        "gpu-host: probing",
                        "metal2vulkan-runtime refused it (Adreno (TM) 740: the device is below the"
                                + " runtime's floor: it lacks VK_EXT_calibrated_timestamps;"
                                + " VkPhysicalDeviceFeatures.shaderInt64)",
                        "gpu-host: ended",
                        "metal2vulkan-runtime refused it (Turnip: the device is below the runtime's"
                                + " floor: it lacks VK_EXT_calibrated_timestamps;"
                                + " VkPhysicalDeviceVulkan12Features.shaderOutputLayer)"),
                Arrays.asList("VK_EXT_calibrated_timestamps"), DeviceCheck.Need.OTHER);
        // One refusal, and the reason is the one iDroid cannot work around, wherever it is named.
        missing(Collections.singletonList(ADRENO_740),
                DeviceCheck.features(ADRENO_740), DeviceCheck.Need.SHADER_INT64);
        // A device that answered, or a check that did not finish, holds no refusal to explain.
        unexplained(Arrays.asList("gpu-host: listening on @dev.idroid.panel.gpu-probe.1", "gpu-host: ended"));
        // A message the runtime wrapped over lines is joined.
        missing(Arrays.asList("gpu-host: probing",
                        "metal2vulkan-runtime refused it (Adreno (TM) 740: the device is below the runtime's floor: it lacks",
                        "VK_EXT_calibrated_timestamps; VkPhysicalDeviceFeatures.shaderInt64;",
                        "VkPhysicalDeviceVulkan12Features.shaderOutputLayer)",
                        "gpu-host: ended"),
                Arrays.asList("VK_EXT_calibrated_timestamps", "VkPhysicalDeviceFeatures.shaderInt64",
                        "VkPhysicalDeviceVulkan12Features.shaderOutputLayer"),
                DeviceCheck.Need.SHADER_INT64);
        // Drivers that each lack something different share nothing: naming one driver's features
        // would say the device lacks what another driver has, so nothing is said.
        unexplained(Arrays.asList(
                "metal2vulkan-runtime refused it (Adreno: the device is below the runtime's floor:"
                        + " it lacks VkPhysicalDeviceFeatures.shaderInt64)",
                "metal2vulkan-runtime refused it (Turnip: the device is below the runtime's floor:"
                        + " it lacks VkPhysicalDeviceVulkan12Features.shaderOutputLayer)"));
        // A refusal that names nothing is not a reason, and must not be read as an empty list.
        unexplained(Collections.singletonList(
                "metal2vulkan-runtime refused it (Adreno: the device is below the runtime's floor: it lacks"));
        // A probe that refused a driver and then took the device ended taken.
        unexplained(Arrays.asList(
                "metal2vulkan-runtime refused it (Adreno: the device is below the runtime's floor:"
                        + " it lacks VkPhysicalDeviceFeatures.shaderInt64)",
                "gpu-host: listening on @dev.idroid.panel.gpu-probe.2"));

        // The check as one text: the facts as device.txt writes them, then the verdict, the
        // reason on one line, and the names the runtime wrote.
        report("- Device: Xiaomi 2304FPN6DC\n- SoC: Qualcomm SM8550\n", "cannot draw for iOS",
                "The driver cannot do 64-bit integer arithmetic in shaders.\niDroid cannot work around it.",
                DeviceCheck.missing(Collections.singletonList(ADRENO_740)), "REFUSED\ngpu-host: ended",
                "- Device: Xiaomi 2304FPN6DC\n- SoC: Qualcomm SM8550\n"
                        + "- GPU: cannot draw for iOS\n"
                        + "- GPU reason: The driver cannot do 64-bit integer arithmetic in shaders."
                        + " iDroid cannot work around it.\n"
                        + "- GPU missing: VK_EXT_calibrated_timestamps; VkPhysicalDeviceFeatures.shaderInt64;"
                        + " VkPhysicalDeviceFeatures.shaderTessellationAndGeometryPointSize;"
                        + " VkPhysicalDeviceVulkan12Features.shaderOutputLayer;"
                        + " VkPhysicalDeviceVulkan12Features.shaderOutputViewportIndex;"
                        + " the calibrateable time domain VK_TIME_DOMAIN_DEVICE_EXT\n");
        // A check that found no refusal carries its own detail instead: it is the only account
        // of a check that did not finish, and it was what Copy gave before.
        report("- Device: Pixel 9a", "the check did not finish", null, null,
                "FAILED\ngpu-host: cannot listen on @dev.idroid.panel.gpu-probe.1: Address already in use",
                "- Device: Pixel 9a\n- GPU: the check did not finish\n- GPU detail:\nFAILED\n"
                        + "gpu-host: cannot listen on @dev.idroid.panel.gpu-probe.1: Address already in use\n");
        // A pass says the verdict alone, and adds the facts' last newline.
        report("- Device: Pixel 9a", "ok", null, null, null, "- Device: Pixel 9a\n- GPU: ok\n");

        // device.txt's line, for the issue triage: what the probe's last attempt came to.
        summary(Collections.singletonList(ADRENO_740),
                "- GPU check: refused, missing VK_EXT_calibrated_timestamps;"
                        + " VkPhysicalDeviceFeatures.shaderInt64;"
                        + " VkPhysicalDeviceFeatures.shaderTessellationAndGeometryPointSize;"
                        + " VkPhysicalDeviceVulkan12Features.shaderOutputLayer;"
                        + " VkPhysicalDeviceVulkan12Features.shaderOutputViewportIndex;"
                        + " the calibrateable time domain VK_TIME_DOMAIN_DEVICE_EXT\n");
        summary(Arrays.asList("metal2vulkan-runtime refused it (Adreno: the device is below the"
                + " runtime's floor: it lacks VkPhysicalDeviceFeatures.shaderInt64)",
                "gpu-host: listening on @dev.idroid.panel.gpu-probe.2"), "- GPU check: passed\n");
        summary(Collections.emptyList(), "");
        // A refusal, then an attempt that did not finish: the last attempt speaks, so the shared
        // report says nothing about a refusal the probe did not end on.
        summary(Arrays.asList("gpu-host: Vulkan through the driver in /data/app/lib/arm64/",
                ADRENO_740,
                "gpu-host: Vulkan through the driver in /data/app/lib/arm64/",
                "gpu-host: quiesced (not clean)"), "");
        // An attempt that announces itself and then prints nothing does not inherit the
        // refusal of the attempt before it.
        summary(Arrays.asList("gpu-probe: attempt 1 of 2: the device's driver",
                ADRENO_740,
                "gpu-probe: attempt 2 of 2: Turnip",
                "gpu-host: quiesced (not clean)"), "");
        // The last attempt's own names, including one no earlier attempt named.
        summary(Arrays.asList("gpu-probe: attempt 1 of 2: the device's driver",
                "metal2vulkan-runtime refused it (Adreno: the device is below the runtime's"
                        + " floor: it lacks VkPhysicalDeviceFeatures.shaderInt64)",
                "gpu-probe: attempt 2 of 2: Turnip",
                "metal2vulkan-runtime refused it (Adreno: the device is below the runtime's"
                        + " floor: it lacks VkPhysicalDeviceVulkan12Features.nullDescriptor)"),
                "- GPU check: refused, missing VkPhysicalDeviceVulkan12Features.nullDescriptor\n");
        // The refusal's own suffix is not a feature, and an earlier attempt that listened
        // does not make the last one a pass.
        summary(Arrays.asList("gpu-probe: attempt 1 of 2: the device's driver",
                "gpu-host: listening on @dev.idroid.panel.gpu-probe.1",
                "gpu-probe: attempt 2 of 2: Turnip",
                "gpu-host: quiesced (not clean)"), "");
        summary(Arrays.asList("gpu-probe: attempt 1 of 2: Turnip",
                "reims-vgpu: Adreno (TM) 740: the device is below the runtime's floor: it lacks"
                        + " VkPhysicalDeviceFeatures.shaderInt64);"
                        + " refused (rt-refused-no-device), the first of its kind"),
                "- GPU check: refused, missing VkPhysicalDeviceFeatures.shaderInt64\n");
        // And the same refusal as the last attempt's is still a refusal.
        summary(Arrays.asList("gpu-host: Vulkan through the driver in /data/app/lib/arm64/",
                "gpu-host: quiesced (not clean)",
                "gpu-host: Vulkan through the driver in /data/app/lib/arm64/",
                ADRENO_740),
                "- GPU check: refused, missing VK_EXT_calibrated_timestamps;"
                        + " VkPhysicalDeviceFeatures.shaderInt64;"
                        + " VkPhysicalDeviceFeatures.shaderTessellationAndGeometryPointSize;"
                        + " VkPhysicalDeviceVulkan12Features.shaderOutputLayer;"
                        + " VkPhysicalDeviceVulkan12Features.shaderOutputViewportIndex;"
                        + " the calibrateable time domain VK_TIME_DOMAIN_DEVICE_EXT\n");

        // What each name is, and that a name it does not know stays OTHER.
        if (!DeviceCheck.is(DeviceCheck.Need.SHADER_INT64, "VkPhysicalDeviceFeatures.shaderInt64")
                || !DeviceCheck.is(DeviceCheck.Need.OUTPUT_LAYER, "shaderOutputLayer")
                || !DeviceCheck.is(DeviceCheck.Need.STORAGE_BUFFER_8BIT,
                        "VkPhysicalDeviceVulkan12Features.storageBuffer8BitAccess")
                || DeviceCheck.is(DeviceCheck.Need.SHADER_INT64, "shaderInt64x")) {
            throw new AssertionError("feature names");
        }
        System.out.println("DeviceCheckTest: ok");
    }
}
