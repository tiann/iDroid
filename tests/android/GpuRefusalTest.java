// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The sentence the setup screen shows when the GPU check refuses a device: it must name the GPU,
 * why the driver was refused and what the device does instead.
 *
 * The lines below are the probe's own, from a phone whose GPU has no driver the runtime accepts
 * (issue #5847: MT6855, PowerVR, the bundled Turnip loaded and finding no device).
 */
public class GpuRefusalTest {
    private static final List<String> REFUSED = Arrays.asList(
            "gpu-host: Vulkan through the driver in /data/app/~~abc/dev.idroid.panel-1/lib/arm64/",
            "libidroid_vulkan: the driver /data/app/~~abc/dev.idroid.panel-1/lib/arm64/libvulkan_freedreno.so",
            "gpu-host: no graphics device (status 5)",
            "reims-vgpu: MTLCreateSystemDefaultDevice: metal2vulkan-runtime refused it "
                    + "(the loader lists no physical device)",
            "gpu-host: Vulkan through the 1.3 adapter",
            "vulkan_adapt: on: Vulkan 1.1 and 1.2 devices are shown as 1.3");

    private static void checkRefusedNamesTheDeviceAndTheReason() {
        String reason = GpuRefusal.reason("MT6855", REFUSED, true);
        if (reason == null) throw new AssertionError("no reason for a refused probe");
        if (!reason.contains("MT6855")) throw new AssertionError(reason);
        if (!reason.contains("the loader lists no physical device")) throw new AssertionError(reason);
        if (!reason.contains("libvulkan_freedreno.so")) throw new AssertionError(reason);
        if (!reason.contains("processor")) throw new AssertionError(reason);
    }

    private static void checkCpuSentenceOnlyWhenSetupOffersIt() {
        String offered = GpuRefusal.reason("MT6855", REFUSED, true);
        if (offered == null || !offered.contains("can draw on the processor"))
            throw new AssertionError("Setup offers the choice and the sentence does not say it: " + offered);
        String taken = GpuRefusal.reason("MT6855", REFUSED, false);
        if (taken == null) throw new AssertionError("no reason when the choice is already made");
        if (taken.contains("processor"))
            throw new AssertionError("names a choice this screen does not offer: " + taken);
        if (!taken.contains("MT6855")) throw new AssertionError("lost the device name: " + taken);
        if (!taken.contains("the loader lists no physical device"))
            throw new AssertionError("lost the reason: " + taken);
    }

    private static void checkVisionOsNeverOffersTheChoice() {
        if (GpuRefusal.offersCpu(false, true))
            throw new AssertionError("visionOS shows a GPU is required, not a choice");
        if (!GpuRefusal.offersCpu(false, false))
            throw new AssertionError("a phone that has not allowed CPU rendering is offered it");
        if (GpuRefusal.offersCpu(true, false))
            throw new AssertionError("the choice is offered after it was made");
    }

    private static void checkTheGpuNameWinsWhenTheLogHasIt() {
        List<String> lines = Arrays.asList(
                "gpu-host: Vulkan through the device's own driver",
                "vulkan_adapt: PowerVR Rogue GE8320: Vulkan 1.1.0, shown as 1.3",
                "reims-vgpu: MTLCreateSystemDefaultDevice: metal2vulkan-runtime refused it "
                        + "(the device is below the runtime floor: it lacks VK_EXT_robustness2)");
        String reason = GpuRefusal.reason("MT6855", lines, true);
        if (reason == null) throw new AssertionError("no reason");
        if (!reason.contains("PowerVR Rogue GE8320")) throw new AssertionError(reason);
        if (reason.contains("MT6855")) throw new AssertionError("named the chip instead of the GPU: " + reason);
    }

    private static void checkANameWithAParenthesisIsClosed() {
        String reason = GpuRefusal.reason("SM8750", Arrays.asList(
                "vulkan_adapt: Adreno (TM: Vulkan 1.3.0, shown as 1.3",
                "reims-vgpu: MTLCreateSystemDefaultDevice: metal2vulkan-runtime refused it "
                        + "(no physical device)"), true);
        if (reason == null || !reason.contains("Adreno (TM)")) throw new AssertionError(reason);
        if (reason.contains("(TM,") || reason.contains("(TM,")) throw new AssertionError(reason);
        if (!reason.contains("can draw on the processor")) throw new AssertionError(reason);
        if (reason.contains("will draw on the processor")) throw new AssertionError("promises the fallback: " + reason);
    }

    private static void checkFloorIsNamed() {
        String reason = GpuRefusal.reason("SM8750", Arrays.asList(
                "gpu-host: Vulkan through the device's own driver",
                "reims-vgpu: the device is below the runtime floor: it lacks VK_EXT_robustness2"), true);
        if (reason == null || !reason.contains("below the runtime floor")) throw new AssertionError(reason);
        if (reason.contains("driver loaded")) throw new AssertionError("named a driver that never loaded: " + reason);
    }

    private static void checkNoDeviceWithoutRefusal() {
        String reason = GpuRefusal.reason("MT6855", Arrays.asList(
                "gpu-host: no graphics device (status 5)"), true);
        if (reason == null || !reason.contains("found no graphics device")) throw new AssertionError(reason);
    }

    private static void checkNothingToSay() {
        if (GpuRefusal.reason("SM8750", Collections.singletonList("gpu-host: the host is up"), true) != null)
            throw new AssertionError("invented a reason for a probe that said nothing");
    }

    private static void checkDriverIsTheLastOneLoaded() {
        List<String> lines = Arrays.asList(
                "libidroid_vulkan: the driver /x/libvulkan_freedreno.so",
                "libidroid_vulkan: the driver /y/libvulkan_panfrost.so");
        if (!"libvulkan_panfrost.so".equals(GpuRefusal.driver(lines)))
            throw new AssertionError(GpuRefusal.driver(lines));
    }

    public static void main(String[] args) {
        checkRefusedNamesTheDeviceAndTheReason();
        checkCpuSentenceOnlyWhenSetupOffersIt();
        checkVisionOsNeverOffersTheChoice();
        checkTheGpuNameWinsWhenTheLogHasIt();
        checkANameWithAParenthesisIsClosed();
        checkFloorIsNamed();
        checkNoDeviceWithoutRefusal();
        checkNothingToSay();
        checkDriverIsTheLastOneLoaded();
        System.out.println("gpu refusal: all ok");
    }
}
