// SPDX-License-Identifier: GPL-3.0-or-later
// ARM Mali-G615 system driver workarounds for libidroid_vulkan.so (vulkan_shim.c)
// and system-driver detection shared with gpu-host.cpp and vulkanmalitest.c.

#ifndef IDROID_VULKAN_MALI_H
#define IDROID_VULKAN_MALI_H

#include <stdint.h>
#include <string.h>
#include <vulkan/vulkan.h>

#ifdef __cplusplus
extern "C" {
#endif

#ifndef IDROID_VK_DRIVER_ID_ARM_PROPRIETARY
#define IDROID_VK_DRIVER_ID_ARM_PROPRIETARY 9
#endif

// True when the Mali-G615 runtime fix should wrap Android's Vulkan HAL (IDROID_VULKAN_MALI_G615=1,
// or ARM Mali kbase present unless opted out via IDROID_VULKAN_DISABLE_MALI_FIX=1).
int idroid_mali_g615_enabled(void);

// True when physical device properties describe ARM's proprietary Mali-G615 Vulkan driver
// (excludes Mesa PanVK, non-ARM vendors, and other Mali generations such as G715/G925).
static inline int idroid_is_mali_g615_driver(const VkPhysicalDeviceProperties* props,
                                             const VkPhysicalDeviceDriverProperties* drv) {
    if (!props) return 0;
    if (props->vendorID != 0x13B5u) return 0;
    if (drv && drv->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES &&
        drv->driverID != (VkDriverId)IDROID_VK_DRIVER_ID_ARM_PROPRIETARY) {
        return 0;
    }
    return strncmp(props->deviceName, "Mali-G615", 9) == 0;
}

// Narrows conservative ALL_COMMANDS memory and image barriers in `src` for tiled Mali GPUs.
// Returns 1 and populates `out` using caller-supplied scratch arrays if any field changed, or 0
// when `src` needs no modification.
int idroid_mali_narrow_barrier2(const VkDependencyInfo* src,
                                VkDependencyInfo* out,
                                VkMemoryBarrier2* mem_scratch,
                                uint32_t mem_cap,
                                VkImageMemoryBarrier2* img_scratch,
                                uint32_t img_cap);

#ifdef __cplusplus
}
#endif

#endif
