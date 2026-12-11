// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <vulkan/vulkan.h>
#include <stdlib.h>
#include <string.h>

// metal2vulkan's extended-range shader blends need primitive-ordered input attachments.
// Its feedback-loop path has no input attachments, so offering that optional path prevents
// WebKit's RGB10A8_2P_XR10 pipelines from using the supported lowering (upstream #152).
// Prefer the ordered path only when the driver actually supplies the required feature.
// Both extension queries must expose the same list, including truncated enumeration.
static VkResult idroid_device_extensions(PFN_vkEnumerateDeviceExtensionProperties enumerate,
        PFN_vkGetPhysicalDeviceFeatures2 features, VkPhysicalDevice device, const char *layer,
        uint32_t *count, VkExtensionProperties *properties) {
    if (layer || !features) return enumerate(device, layer, count, properties);

    VkExtensionProperties *all = NULL;
    uint32_t size = 0;
    VkResult result = VK_INCOMPLETE;
    for (unsigned attempt = 0; attempt < 4 && result == VK_INCOMPLETE; ++attempt) {
        free(all);
        all = NULL;
        result = enumerate(device, NULL, &size, NULL);
        if (result != VK_SUCCESS) return result;
        if (!size) { *count = 0; return VK_SUCCESS; }
        all = calloc(size, sizeof *all);
        if (!all) return VK_ERROR_OUT_OF_HOST_MEMORY;
        result = enumerate(device, NULL, &size, all);
    }
    if (result != VK_SUCCESS) {
        free(all);
        // No entries have reached the caller if the driver's list never settles.
        // In particular, VK_INCOMPLETE must not leave the caller's capacity as a count.
        *count = 0;
        return result;
    }

    VkBool32 ordered = VK_FALSE;
    for (uint32_t i = 0; i < size; ++i) {
        if (!strcmp(all[i].extensionName, VK_EXT_RASTERIZATION_ORDER_ATTACHMENT_ACCESS_EXTENSION_NAME)) {
            VkPhysicalDeviceRasterizationOrderAttachmentAccessFeaturesEXT order = {
                .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RASTERIZATION_ORDER_ATTACHMENT_ACCESS_FEATURES_EXT
            };
            VkPhysicalDeviceFeatures2 info = {
                .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &order
            };
            features(device, &info);
            ordered = order.rasterizationOrderColorAttachmentAccess;
            break;
        }
    }
    uint32_t available = 0, written = 0;
    const uint32_t capacity = properties ? *count : 0;
    for (uint32_t i = 0; i < size; ++i) {
        if (ordered && (!strcmp(all[i].extensionName, "VK_EXT_attachment_feedback_loop_layout")
                || !strcmp(all[i].extensionName, "VK_EXT_attachment_feedback_loop_dynamic_state")))
            continue;
        if (properties && written < capacity) properties[written++] = all[i];
        ++available;
    }
    free(all);
    *count = properties ? written : available;
    return properties && written < available ? VK_INCOMPLETE : VK_SUCCESS;
}
