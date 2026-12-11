// SPDX-License-Identifier: GPL-3.0-or-later
// Pure loader-policy test; requires Vulkan headers, no Vulkan driver or instance.
#include "../../gpu/host/vulkan_features.h"
#include <assert.h>
#include <stdio.h>

static VkBool32 ordered = VK_TRUE;
static VkResult driver_error = VK_SUCCESS;
static int transient_incomplete;
static const char *names[] = {
    "VK_KHR_swapchain", "VK_EXT_attachment_feedback_loop_layout",
    "VK_EXT_rasterization_order_attachment_access",
    "VK_EXT_attachment_feedback_loop_dynamic_state", "VK_KHR_maintenance8"
};

static VKAPI_ATTR VkResult VKAPI_CALL enumerate(VkPhysicalDevice device, const char *layer,
        uint32_t *count, VkExtensionProperties *properties) {
    (void)device; (void)layer;
    if (driver_error != VK_SUCCESS) return driver_error;
    const uint32_t size = sizeof names / sizeof *names;
    if (!properties) { *count = size; return VK_SUCCESS; }
    uint32_t n = *count < size ? *count : size;
    for (uint32_t i = 0; i < n; ++i) {
        memset(&properties[i], 0, sizeof properties[i]);
        strcpy(properties[i].extensionName, names[i]);
        properties[i].specVersion = i + 1;
    }
    *count = n;
    if (transient_incomplete) { --transient_incomplete; return VK_INCOMPLETE; }
    return n < size ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL features(VkPhysicalDevice device, VkPhysicalDeviceFeatures2 *info) {
    (void)device;
    VkPhysicalDeviceRasterizationOrderAttachmentAccessFeaturesEXT *order = info->pNext;
    assert(order->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RASTERIZATION_ORDER_ATTACHMENT_ACCESS_FEATURES_EXT);
    order->rasterizationOrderColorAttachmentAccess = ordered;
}

#define QUERY(layer, count, values) idroid_device_extensions(enumerate, features, VK_NULL_HANDLE, layer, count, values)
int main(void) {
    uint32_t count = 0;
    VkExtensionProperties list[7];
    assert(QUERY(NULL, &count, NULL) == VK_SUCCESS && count == 3);
    count = 7;
    assert(QUERY(NULL, &count, list) == VK_SUCCESS && count == 3);
    assert(!strcmp(list[0].extensionName, names[0]) && list[0].specVersion == 1);
    assert(!strcmp(list[1].extensionName, names[2]) && list[1].specVersion == 3);
    assert(!strcmp(list[2].extensionName, names[4]) && list[2].specVersion == 5);
    count = 1;
    assert(QUERY(NULL, &count, list) == VK_INCOMPLETE && count == 1);
    assert(!strcmp(list[0].extensionName, names[0]));
    count = 0;
    assert(QUERY(NULL, &count, list) == VK_INCOMPLETE && count == 0);
    count = 3;
    assert(QUERY(NULL, &count, list) == VK_SUCCESS && count == 3);
    ordered = VK_FALSE;
    assert(QUERY(NULL, &count, NULL) == VK_SUCCESS && count == 5);
    count = 7;
    assert(QUERY(NULL, &count, list) == VK_SUCCESS && count == 5);
    assert(!strcmp(list[1].extensionName, names[1]));
    ordered = VK_TRUE;
    const char *order_extension = names[2];
    names[2] = "VK_KHR_maintenance5";
    assert(QUERY(NULL, &count, NULL) == VK_SUCCESS && count == 5);
    names[2] = order_extension;
    assert(QUERY("a-layer", &count, NULL) == VK_SUCCESS && count == 5);
    assert(idroid_device_extensions(enumerate, NULL, VK_NULL_HANDLE, NULL, &count, NULL) == VK_SUCCESS && count == 5);
    transient_incomplete = 1;
    assert(QUERY(NULL, &count, NULL) == VK_SUCCESS && count == 3);
    transient_incomplete = 5;
    count = 7;
    assert(QUERY(NULL, &count, list) == VK_INCOMPLETE && count == 0);
    transient_incomplete = 0;
    driver_error = VK_ERROR_DEVICE_LOST;
    assert(QUERY(NULL, &count, NULL) == VK_ERROR_DEVICE_LOST);
    puts("Vulkan feature policy: count, contents, truncation, capability, layer, retry and error checks passed");
    return 0;
}
