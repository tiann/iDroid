// SPDX-License-Identifier: GPL-3.0-or-later
// Host test of vulkan_mali's Mali-G615 detection, barrier narrowing, queue clamping, priority
// injection, and WSI SYNC_FD release synchronization.
// Built by scripts/test-host.sh with NDK/system Vulkan headers and mocked ICD callbacks.
#define _POSIX_C_SOURCE 200809L
#define IDROID_MALI_NO_HAL_LOADER 1
#include <assert.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include "../../gpu/host/vulkan_mali.c"
#ifndef VK_KHR_global_priority
#define VK_ERROR_NOT_PERMITTED_KHR (-1000174001)
#endif

static VkInstance const MOCK_INSTANCE = (VkInstance)(uintptr_t)0x1001;
static VkPhysicalDevice const MOCK_PHYS_G615 = (VkPhysicalDevice)(uintptr_t)0x2001;
static VkPhysicalDevice const MOCK_PHYS_G715 = (VkPhysicalDevice)(uintptr_t)0x2002;
static VkDevice const MOCK_DEV_G615 = (VkDevice)(uintptr_t)0x3001;
static VkDevice const MOCK_DEV_G715 = (VkDevice)(uintptr_t)0x3002;
static VkQueue const MOCK_QUEUE = (VkQueue)(uintptr_t)0x4001;
static VkCommandBuffer const MOCK_CB = (VkCommandBuffer)(uintptr_t)0x5001;
static VkImage const MOCK_IMAGE = (VkImage)(uintptr_t)0x6001;
static VkSemaphore const MOCK_SEM = (VkSemaphore)(uintptr_t)0x7001;
static VkFence const MOCK_FENCE = (VkFence)(uintptr_t)0x8001;

typedef struct {
    int reject_high_prio_once;
    int submit_fail;
    int get_fence_fd_fail;
    int saw_ext_fence;
    int saw_ext_fence_fd;
    int saw_global_prio_ext;
    uint32_t last_created_queue_count;
    uint32_t last_global_prio;
    uint32_t get_queue_req_index;
    uint32_t submit_calls;
    uint32_t last_submit_wait_count;
    uint32_t wait_fence_calls;
    uint32_t release_calls;
    uint32_t last_release_wait_count;
    uint32_t acquire_calls;
    int release_driver_fd;
    int fence_export_fd;
    int merged_fd;
    int barrier_calls;
    VkDependencyInfo last_dep;
    VkMemoryBarrier2 last_mem_barriers[4];
    VkImageMemoryBarrier2 last_img_barriers[4];
} MockState;

static MockState mock;

static void mock_reset(void) {
    memset(&mock, 0, sizeof(mock));
    mock.release_driver_fd = -1;
    mock.fence_export_fd = -1;
    mock.merged_fd = -1;

    pthread_mutex_lock(&g_mali_mu);
    memset(g_instances, 0, sizeof(g_instances));
    memset(g_phys, 0, sizeof(g_phys));
    memset(g_devices, 0, sizeof(g_devices));
    memset(g_queues, 0, sizeof(g_queues));
    __atomic_store_n(&g_fast_device, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&g_active_device_count, 0, __ATOMIC_RELEASE);
    pthread_mutex_unlock(&g_mali_mu);
}

static VkResult VKAPI_PTR mock_CreateInstance(const VkInstanceCreateInfo* ci,
                                              const VkAllocationCallbacks* alloc,
                                              VkInstance* out) {
    (void)ci;
    (void)alloc;
    *out = MOCK_INSTANCE;
    return VK_SUCCESS;
}

static void VKAPI_PTR mock_DestroyInstance(VkInstance inst, const VkAllocationCallbacks* alloc) {
    (void)inst;
    (void)alloc;
}

static VkResult VKAPI_PTR mock_EnumeratePhysicalDevices(VkInstance inst,
                                                        uint32_t* count,
                                                        VkPhysicalDevice* out) {
    (void)inst;
    if (!out) {
        *count = 2;
        return VK_SUCCESS;
    }
    if (*count >= 1) out[0] = MOCK_PHYS_G615;
    if (*count >= 2) out[1] = MOCK_PHYS_G715;
    *count = *count >= 2 ? 2 : *count;
    return VK_SUCCESS;
}

static void VKAPI_PTR mock_GetPhysicalDeviceProperties(VkPhysicalDevice phys,
                                                       VkPhysicalDeviceProperties* props) {
    memset(props, 0, sizeof(*props));
    if (phys == MOCK_PHYS_G615) {
        props->vendorID = 0x13B5u;
        props->deviceID = 0xb8a31030u;
        props->apiVersion = VK_API_VERSION_1_3;
        props->driverVersion = (44u << 22);
        snprintf(props->deviceName, sizeof(props->deviceName), "Mali-G615 MC6");
    } else {
        props->vendorID = 0x13B5u;
        props->deviceID = 0xc8010000u;
        props->apiVersion = VK_API_VERSION_1_3;
        props->driverVersion = (54u << 22);
        snprintf(props->deviceName, sizeof(props->deviceName), "Mali-G715-Immortalis MC11");
    }
}

static void VKAPI_PTR mock_GetPhysicalDeviceProperties2(VkPhysicalDevice phys,
                                                        VkPhysicalDeviceProperties2* out) {
    mock_GetPhysicalDeviceProperties(phys, &out->properties);
    for (VkBaseOutStructure* p = out->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES) {
            VkPhysicalDeviceDriverProperties* d = (VkPhysicalDeviceDriverProperties*)p;
            d->driverID = (VkDriverId)VK_DRIVER_ID_ARM_PROPRIETARY;
        }
    }
}

static VkResult VKAPI_PTR mock_EnumerateDeviceExtensionProperties(
    VkPhysicalDevice phys,
    const char* layer,
    uint32_t* count,
    VkExtensionProperties* out) {
    (void)phys;
    (void)layer;
    static const char* const names[] = {
        VK_KHR_EXTERNAL_FENCE_EXTENSION_NAME,
        VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME,
        VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME,
    };
    const uint32_t n = (uint32_t)(sizeof(names) / sizeof(names[0]));
    if (!out) {
        *count = n;
        return VK_SUCCESS;
    }
    uint32_t copy = *count < n ? *count : n;
    for (uint32_t i = 0; i < copy; ++i) {
        memset(&out[i], 0, sizeof(out[i]));
        snprintf(out[i].extensionName, sizeof(out[i].extensionName), "%s", names[i]);
        out[i].specVersion = 1;
    }
    *count = copy;
    return copy < n ? VK_INCOMPLETE : VK_SUCCESS;
}

static void VKAPI_PTR mock_GetPhysicalDeviceQueueFamilyProperties(
    VkPhysicalDevice phys,
    uint32_t* count,
    VkQueueFamilyProperties* out) {
    if (!out) {
        *count = 1;
        return;
    }
    if (*count > 0) {
        out[0].queueFlags = VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT | VK_QUEUE_TRANSFER_BIT;
        out[0].queueCount = (phys == MOCK_PHYS_G615) ? 2U : 4U;
        out[0].timestampValidBits = 64U;
        *count = 1;
    }
}

static void VKAPI_PTR mock_GetPhysicalDeviceQueueFamilyProperties2(
    VkPhysicalDevice phys,
    uint32_t* count,
    VkQueueFamilyProperties2* out) {
    if (!out) {
        *count = 1;
        return;
    }
    if (*count > 0) {
        out[0].queueFamilyProperties.queueFlags =
            VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT | VK_QUEUE_TRANSFER_BIT;
        out[0].queueFamilyProperties.queueCount = (phys == MOCK_PHYS_G615) ? 2U : 4U;
        out[0].queueFamilyProperties.timestampValidBits = 64U;
        *count = 1;
    }
}

static VkResult VKAPI_PTR mock_CreateDevice(VkPhysicalDevice phys,
                                            const VkDeviceCreateInfo* ci,
                                            const VkAllocationCallbacks* alloc,
                                            VkDevice* out) {
    (void)alloc;
    mock.saw_ext_fence = 0;
    mock.saw_ext_fence_fd = 0;
    mock.saw_global_prio_ext = 0;
    mock.last_global_prio = 0;
    for (uint32_t i = 0; i < ci->enabledExtensionCount; ++i) {
        const char* ext = ci->ppEnabledExtensionNames[i];
        if (strcmp(ext, VK_KHR_EXTERNAL_FENCE_EXTENSION_NAME) == 0) mock.saw_ext_fence = 1;
        if (strcmp(ext, VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME) == 0) mock.saw_ext_fence_fd = 1;
        if (strcmp(ext, VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME) == 0) mock.saw_global_prio_ext = 1;
    }
    if (ci->queueCreateInfoCount > 0 && ci->pQueueCreateInfos) {
        mock.last_created_queue_count = ci->pQueueCreateInfos[0].queueCount;
        for (const VkBaseInStructure* p = (const VkBaseInStructure*)ci->pQueueCreateInfos[0].pNext;
             p; p = p->pNext) {
            if (p->sType == VK_STRUCTURE_TYPE_DEVICE_QUEUE_GLOBAL_PRIORITY_CREATE_INFO_KHR) {
                mock.last_global_prio =
                    ((const VkDeviceQueueGlobalPriorityCreateInfoKHR*)p)->globalPriority;
            }
        }
    }
    if (mock.reject_high_prio_once && mock.last_global_prio == VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR) {
        mock.reject_high_prio_once = 0;
        return VK_ERROR_NOT_PERMITTED_KHR;
    }
    *out = (phys == MOCK_PHYS_G615) ? MOCK_DEV_G615 : MOCK_DEV_G715;
    return VK_SUCCESS;
}

static void VKAPI_PTR mock_DestroyDevice(VkDevice dev, const VkAllocationCallbacks* alloc) {
    (void)dev;
    (void)alloc;
}

static void VKAPI_PTR mock_GetDeviceQueue(VkDevice dev,
                                          uint32_t family,
                                          uint32_t index,
                                          VkQueue* q) {
    (void)dev;
    (void)family;
    mock.get_queue_req_index = index;
    *q = MOCK_QUEUE;
}

static VkResult VKAPI_PTR mock_CreateFence(VkDevice dev,
                                           const VkFenceCreateInfo* ci,
                                           const VkAllocationCallbacks* alloc,
                                           VkFence* out) {
    (void)dev;
    (void)ci;
    (void)alloc;
    *out = MOCK_FENCE;
    return VK_SUCCESS;
}

static void VKAPI_PTR mock_DestroyFence(VkDevice dev,
                                        VkFence f,
                                        const VkAllocationCallbacks* alloc) {
    (void)dev;
    (void)f;
    (void)alloc;
}

static VkResult VKAPI_PTR mock_ResetFences(VkDevice dev, uint32_t n, const VkFence* f) {
    (void)dev;
    (void)n;
    (void)f;
    return VK_SUCCESS;
}

static VkResult VKAPI_PTR mock_WaitForFences(VkDevice dev,
                                             uint32_t n,
                                             const VkFence* f,
                                             VkBool32 all,
                                             uint64_t timeout) {
    (void)dev;
    (void)n;
    (void)f;
    (void)all;
    (void)timeout;
    mock.wait_fence_calls++;
    return VK_SUCCESS;
}

static VkResult VKAPI_PTR mock_QueueSubmit(VkQueue q,
                                           uint32_t count,
                                           const VkSubmitInfo* submits,
                                           VkFence fence) {
    (void)q;
    (void)fence;
    mock.submit_calls++;
    mock.last_submit_wait_count = (count > 0 && submits) ? submits[0].waitSemaphoreCount : 0U;
    return mock.submit_fail ? VK_ERROR_DEVICE_LOST : VK_SUCCESS;
}

static VkResult VKAPI_PTR mock_GetFenceFdKHR(VkDevice dev,
                                             const VkFenceGetFdInfoKHR* info,
                                             int* fd) {
    (void)dev;
    (void)info;
    if (mock.get_fence_fd_fail) return VK_ERROR_INVALID_EXTERNAL_HANDLE;
    *fd = mock.fence_export_fd;
    return VK_SUCCESS;
}

static VkResult VKAPI_PTR mock_AcquireImageANDROID(VkDevice dev,
                                                   VkImage image,
                                                   int nativeFenceFd,
                                                   VkSemaphore sem,
                                                   VkFence fence) {
    (void)dev;
    (void)image;
    (void)nativeFenceFd;
    (void)sem;
    (void)fence;
    mock.acquire_calls++;
    return VK_SUCCESS;
}

static VkResult VKAPI_PTR mock_SignalReleaseImageANDROID(VkQueue q,
                                                         uint32_t wait_count,
                                                         const VkSemaphore* sems,
                                                         VkImage image,
                                                         int* fd) {
    (void)q;
    (void)sems;
    (void)image;
    mock.release_calls++;
    mock.last_release_wait_count = wait_count;
    *fd = mock.release_driver_fd;
    return VK_SUCCESS;
}

static void VKAPI_PTR mock_CmdPipelineBarrier2(VkCommandBuffer cb, const VkDependencyInfo* dep) {
    (void)cb;
    mock.barrier_calls++;
    mock.last_dep = *dep;
    if (dep->memoryBarrierCount > 0 && dep->memoryBarrierCount <= 4 && dep->pMemoryBarriers) {
        memcpy(mock.last_mem_barriers, dep->pMemoryBarriers,
               dep->memoryBarrierCount * sizeof(VkMemoryBarrier2));
    }
    if (dep->imageMemoryBarrierCount > 0 && dep->imageMemoryBarrierCount <= 4 &&
        dep->pImageMemoryBarriers) {
        memcpy(mock.last_img_barriers, dep->pImageMemoryBarriers,
               dep->imageMemoryBarrierCount * sizeof(VkImageMemoryBarrier2));
    }
}

static PFN_vkVoidFunction VKAPI_PTR mock_GetDeviceProcAddr(VkDevice dev, const char* name);

static PFN_vkVoidFunction VKAPI_PTR mock_GetInstanceProcAddr(VkInstance inst, const char* name) {
    (void)inst;
    if (!name) return NULL;
    if (strcmp(name, "vkCreateInstance") == 0) return (PFN_vkVoidFunction)mock_CreateInstance;
    if (strcmp(name, "vkDestroyInstance") == 0) return (PFN_vkVoidFunction)mock_DestroyInstance;
    if (strcmp(name, "vkEnumeratePhysicalDevices") == 0) {
        return (PFN_vkVoidFunction)mock_EnumeratePhysicalDevices;
    }
    if (strcmp(name, "vkGetPhysicalDeviceProperties") == 0) {
        return (PFN_vkVoidFunction)mock_GetPhysicalDeviceProperties;
    }
    if (strcmp(name, "vkGetPhysicalDeviceProperties2") == 0) {
        return (PFN_vkVoidFunction)mock_GetPhysicalDeviceProperties2;
    }
    if (strcmp(name, "vkEnumerateDeviceExtensionProperties") == 0) {
        return (PFN_vkVoidFunction)mock_EnumerateDeviceExtensionProperties;
    }
    if (strcmp(name, "vkGetPhysicalDeviceQueueFamilyProperties") == 0) {
        return (PFN_vkVoidFunction)mock_GetPhysicalDeviceQueueFamilyProperties;
    }
    if (strcmp(name, "vkGetPhysicalDeviceQueueFamilyProperties2") == 0) {
        return (PFN_vkVoidFunction)mock_GetPhysicalDeviceQueueFamilyProperties2;
    }
    if (strcmp(name, "vkCreateDevice") == 0) return (PFN_vkVoidFunction)mock_CreateDevice;
    if (strcmp(name, "vkGetDeviceProcAddr") == 0) return (PFN_vkVoidFunction)mock_GetDeviceProcAddr;
    if (inst) return mock_GetDeviceProcAddr(VK_NULL_HANDLE, name);
    return NULL;
}

static PFN_vkVoidFunction VKAPI_PTR mock_GetDeviceProcAddr(VkDevice dev, const char* name) {
    (void)dev;
    if (!name) return NULL;
    if (strcmp(name, "vkDestroyDevice") == 0) return (PFN_vkVoidFunction)mock_DestroyDevice;
    if (strcmp(name, "vkGetDeviceQueue") == 0) return (PFN_vkVoidFunction)mock_GetDeviceQueue;
    if (strcmp(name, "vkCreateFence") == 0) return (PFN_vkVoidFunction)mock_CreateFence;
    if (strcmp(name, "vkDestroyFence") == 0) return (PFN_vkVoidFunction)mock_DestroyFence;
    if (strcmp(name, "vkResetFences") == 0) return (PFN_vkVoidFunction)mock_ResetFences;
    if (strcmp(name, "vkWaitForFences") == 0) return (PFN_vkVoidFunction)mock_WaitForFences;
    if (strcmp(name, "vkQueueSubmit") == 0) return (PFN_vkVoidFunction)mock_QueueSubmit;
    if (strcmp(name, "vkGetFenceFdKHR") == 0) return (PFN_vkVoidFunction)mock_GetFenceFdKHR;
    if (strcmp(name, "vkAcquireImageANDROID") == 0) {
        return (PFN_vkVoidFunction)mock_AcquireImageANDROID;
    }
    if (strcmp(name, "vkQueueSignalReleaseImageANDROID") == 0) {
        return (PFN_vkVoidFunction)mock_SignalReleaseImageANDROID;
    }
    if (strcmp(name, "vkCmdPipelineBarrier2") == 0) {
        return (PFN_vkVoidFunction)mock_CmdPipelineBarrier2;
    }
    if (strcmp(name, "vkCmdPipelineBarrier2KHR") == 0) {
        return (PFN_vkVoidFunction)mock_CmdPipelineBarrier2;
    }
    return NULL;
}

static int mock_sync_merge(int fd1, int fd2) {
    assert(fd1 >= 0 && fd2 >= 0);
    return mock.merged_fd;
}

static void test_device_matching(void) {
    VkPhysicalDeviceProperties props;
    VkPhysicalDeviceDriverProperties drv;
    memset(&props, 0, sizeof(props));
    memset(&drv, 0, sizeof(drv));
    drv.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES;
    drv.driverID = (VkDriverId)IDROID_VK_DRIVER_ID_ARM_PROPRIETARY;
    props.vendorID = 0x13B5u;

    snprintf(props.deviceName, sizeof(props.deviceName), "Mali-G615 MC6");
    assert(idroid_is_mali_g615_driver(&props, &drv) == 1);

    snprintf(props.deviceName, sizeof(props.deviceName), "Mali-G615 MC2");
    assert(idroid_is_mali_g615_driver(&props, &drv) == 1);

    // Must not match Mesa PanVK running on Mali-G615 hardware.
    drv.driverID = VK_DRIVER_ID_MESA_PANVK;
    assert(idroid_is_mali_g615_driver(&props, &drv) == 0);

    // Must not match other Mali generations or other vendors.
    drv.driverID = (VkDriverId)IDROID_VK_DRIVER_ID_ARM_PROPRIETARY;
    snprintf(props.deviceName, sizeof(props.deviceName), "Mali-G715-Immortalis MC11");
    assert(idroid_is_mali_g615_driver(&props, &drv) == 0);

    snprintf(props.deviceName, sizeof(props.deviceName), "Mali-G925-Immortalis");
    assert(idroid_is_mali_g615_driver(&props, &drv) == 0);

    props.vendorID = 0x5143u;
    snprintf(props.deviceName, sizeof(props.deviceName), "Mali-G615");
    assert(idroid_is_mali_g615_driver(&props, &drv) == 0);

    unsetenv("IDROID_VULKAN_DISABLE_MALI_FIX");
    setenv("IDROID_VULKAN_MALI_G615", "1", 1);
    assert(idroid_mali_g615_enabled() == 1);
    setenv("IDROID_VULKAN_MALI_G615", "0", 1);
    assert(idroid_mali_g615_enabled() == 0);
    setenv("IDROID_VULKAN_MALI_G615", "1", 1);
    setenv("IDROID_VULKAN_DISABLE_MALI_FIX", "1", 1);
    assert(idroid_mali_g615_enabled() == 0);
    unsetenv("IDROID_VULKAN_DISABLE_MALI_FIX");
    unsetenv("IDROID_VULKAN_MALI_G615");
}

static void test_barrier_narrowing(void) {
    VkMemoryBarrier2 scratch_m[4];
    VkImageMemoryBarrier2 scratch_i[4];
    VkDependencyInfo out;

    // 1. Non-ALL_COMMANDS barriers must stay zero-copy untouched.
    VkMemoryBarrier2 mem_compute = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2,
        .srcStageMask = VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
        .srcAccessMask = VK_ACCESS_2_SHADER_WRITE_BIT,
        .dstStageMask = VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
        .dstAccessMask = VK_ACCESS_2_SHADER_READ_BIT,
    };
    VkDependencyInfo dep_passthrough = {
        .sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO,
        .memoryBarrierCount = 1,
        .pMemoryBarriers = &mem_compute,
    };
    assert(idroid_mali_narrow_barrier2(&dep_passthrough, &out, scratch_m, 4, scratch_i, 4) == 0);

    // 2. ALL_COMMANDS memory barrier narrows to active GPU stages and access masks.
    VkMemoryBarrier2 mem_all = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2,
        .srcStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
        .srcAccessMask = VK_ACCESS_2_MEMORY_WRITE_BIT,
        .dstStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
        .dstAccessMask = VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT,
    };
    VkImageMemoryBarrier2 imgs[4] = {
        {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2,
            .srcStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
            .srcAccessMask = VK_ACCESS_2_MEMORY_WRITE_BIT,
            .dstStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
            .dstAccessMask = VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        },
        {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2,
            .srcStageMask = 0,
            .srcAccessMask = VK_ACCESS_2_MEMORY_WRITE_BIT,
            .dstStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
            .dstAccessMask = VK_ACCESS_2_MEMORY_READ_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            .newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        },
        {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2,
            .srcStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
            .srcAccessMask = VK_ACCESS_2_MEMORY_WRITE_BIT,
            .dstStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
            .dstAccessMask = VK_ACCESS_2_MEMORY_WRITE_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        },
        {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2,
            .srcStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
            .srcAccessMask = VK_ACCESS_2_MEMORY_READ_BIT,
            .dstStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
            .dstAccessMask = VK_ACCESS_2_MEMORY_READ_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        },
    };
    VkDependencyInfo dep = {
        .sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO,
        .memoryBarrierCount = 1,
        .pMemoryBarriers = &mem_all,
        .imageMemoryBarrierCount = 4,
        .pImageMemoryBarriers = imgs,
    };
    assert(idroid_mali_narrow_barrier2(&dep, &out, scratch_m, 4, scratch_i, 4) == 1);
    assert(out.pMemoryBarriers[0].srcStageMask == MALI_GPU_WORK);
    assert(out.pMemoryBarriers[0].dstStageMask == MALI_GPU_WORK);
    assert(out.pMemoryBarriers[0].srcAccessMask == MALI_GPU_WRITE_MASK);
    assert(out.pMemoryBarriers[0].dstAccessMask == MALI_GPU_RW_MASK);

    assert(out.pImageMemoryBarriers[0].srcStageMask == MALI_ALL_SHADERS);
    assert(out.pImageMemoryBarriers[0].srcAccessMask == 0);
    assert(out.pImageMemoryBarriers[0].dstStageMask == VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT);
    assert(out.pImageMemoryBarriers[0].dstAccessMask ==
           (VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT));

    assert(out.pImageMemoryBarriers[1].srcAccessMask == 0);
    assert(out.pImageMemoryBarriers[1].dstStageMask == MALI_ALL_SHADERS);
    assert(out.pImageMemoryBarriers[1].dstAccessMask ==
           (VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_INPUT_ATTACHMENT_READ_BIT));

    assert(out.pImageMemoryBarriers[2].srcStageMask == VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT);
    assert(out.pImageMemoryBarriers[2].srcAccessMask == VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT);
    assert(out.pImageMemoryBarriers[2].dstStageMask == VK_PIPELINE_STAGE_2_TRANSFER_BIT);
    assert(out.pImageMemoryBarriers[2].dstAccessMask == VK_ACCESS_2_TRANSFER_WRITE_BIT);

    assert((out.pImageMemoryBarriers[3].srcStageMask & VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT) != 0);
    assert(out.pImageMemoryBarriers[3].srcAccessMask == 0);
    assert(out.pImageMemoryBarriers[3].dstStageMask == VK_PIPELINE_STAGE_2_TRANSFER_BIT);
    assert(out.pImageMemoryBarriers[3].dstAccessMask == VK_ACCESS_2_TRANSFER_READ_BIT);
}

static void test_queue_clamp_priority_and_wsi_sync(void) {
    mock_reset();
    g_backend_gipa = mock_GetInstanceProcAddr;
    g_backend_gdpa = mock_GetDeviceProcAddr;
    g_sync_merge_fn = mock_sync_merge;

    PFN_vkCreateInstance create_inst =
        (PFN_vkCreateInstance)mali_hal_GetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
    assert(create_inst != NULL);
    VkInstance inst = VK_NULL_HANDLE;
    VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO };
    assert(create_inst(&ici, NULL, &inst) == VK_SUCCESS);

    PFN_vkEnumeratePhysicalDevices enum_pds =
        (PFN_vkEnumeratePhysicalDevices)mali_hal_GetInstanceProcAddr(inst, "vkEnumeratePhysicalDevices");
    assert(enum_pds != NULL);
    uint32_t pd_count = 2;
    VkPhysicalDevice pds[2] = {VK_NULL_HANDLE, VK_NULL_HANDLE};
    assert(enum_pds(inst, &pd_count, pds) == VK_SUCCESS);
    assert(pd_count == 2);

    // Queue family count is clamped to 1 on Mali-G615 and untouched on Mali-G715.
    uint32_t qf_count = 1;
    VkQueueFamilyProperties qfp_g615 = {0};
    VkQueueFamilyProperties qfp_g715 = {0};
    mali_vkGetPhysicalDeviceQueueFamilyProperties(MOCK_PHYS_G615, &qf_count, &qfp_g615);
    assert(qfp_g615.queueCount == 1U);
    qf_count = 1;
    mali_vkGetPhysicalDeviceQueueFamilyProperties(MOCK_PHYS_G715, &qf_count, &qfp_g715);
    assert(qfp_g715.queueCount == 4U);

    // Non-G615 device receives direct backend pointers with zero interception.
    float prios[2] = {1.0f, 1.0f};
    VkDeviceQueueCreateInfo qci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = 0,
        .queueCount = 2,
        .pQueuePriorities = prios,
    };
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &qci,
    };
    VkDevice dev_g715 = VK_NULL_HANDLE;
    assert(mali_vkCreateDevice(MOCK_PHYS_G715, &dci, NULL, &dev_g715) == VK_SUCCESS);
    assert(dev_g715 == MOCK_DEV_G715);
    assert(mock.last_created_queue_count == 2U);
    assert((void*)mali_vkGetDeviceProcAddr(dev_g715, "vkQueueSignalReleaseImageANDROID") ==
           (void*)mock_SignalReleaseImageANDROID);
    mali_vkDestroyDevice(dev_g715, NULL);

    // Mali-G615 device creation clamps queueCount=1, adds external fence + HIGH global priority,
    // and cleanly retries without global priority if refused.
    mock.reject_high_prio_once = 1;
    VkDevice dev_g615 = VK_NULL_HANDLE;
    assert(mali_vkCreateDevice(MOCK_PHYS_G615, &dci, NULL, &dev_g615) == VK_SUCCESS);
    assert(dev_g615 == MOCK_DEV_G615);
    assert(mock.last_created_queue_count == 1U);
    assert(mock.saw_ext_fence == 1 && mock.saw_ext_fence_fd == 1);
    assert(mock.saw_global_prio_ext == 0);
    assert(mock.last_global_prio == 0U);
    mali_vkDestroyDevice(dev_g615, NULL);

    // With global priority permitted, VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR stays active.
    assert(mali_vkCreateDevice(MOCK_PHYS_G615, &dci, NULL, &dev_g615) == VK_SUCCESS);
    assert(mock.saw_global_prio_ext == 1);
    assert(mock.last_global_prio == VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR);

    VkQueue q = VK_NULL_HANDLE;
    mali_vkGetDeviceQueue(dev_g615, 0, 1, &q);
    assert(q == MOCK_QUEUE);
    assert(mock.get_queue_req_index == 0U);

    // WSI SYNC_FD export + SYNC_IOC_MERGE must pass 0 wait semaphores to HAL and close temp fds.
    int p1[2], p2[2], p3[2];
    assert(pipe(p1) == 0 && pipe(p2) == 0 && pipe(p3) == 0);
    mock.fence_export_fd = p1[0];
    mock.release_driver_fd = p2[0];
    mock.merged_fd = p3[0];
    int out_fd = -1;
    assert(mali_vkQueueSignalReleaseImageANDROID(q, 1, &MOCK_SEM, MOCK_IMAGE, &out_fd) == VK_SUCCESS);
    assert(mock.submit_calls == 1 && mock.last_submit_wait_count == 1);
    assert(mock.release_calls == 1 && mock.last_release_wait_count == 0);
    assert(out_fd == p3[0]);
    assert(fcntl(p1[0], F_GETFD) == -1 && errno == EBADF);
    assert(fcntl(p2[0], F_GETFD) == -1 && errno == EBADF);
    close(p1[1]);
    close(p2[1]);
    close(p3[0]);
    close(p3[1]);

    // GetFenceFdKHR failure must drain via WaitForFences and call HAL with 0 wait semaphores.
    mock.get_fence_fd_fail = 1;
    out_fd = -1;
    mock.release_driver_fd = -1;
    assert(mali_vkQueueSignalReleaseImageANDROID(q, 1, &MOCK_SEM, MOCK_IMAGE, &out_fd) == VK_SUCCESS);
    assert(mock.wait_fence_calls == 1);
    assert(mock.release_calls == 2 && mock.last_release_wait_count == 0);
    mock.get_fence_fd_fail = 0;

    // Submit failure before consuming semaphores must fall back with original waitSemaphoreCount.
    mock.submit_fail = 1;
    assert(mali_vkQueueSignalReleaseImageANDROID(q, 1, &MOCK_SEM, MOCK_IMAGE, &out_fd) == VK_SUCCESS);
    assert(mock.release_calls == 3 && mock.last_release_wait_count == 1);
    mock.submit_fail = 0;

    assert(mali_hal_GetInstanceProcAddr(inst, "vkCmdPipelineBarrier2") ==
           (PFN_vkVoidFunction)mali_vkCmdPipelineBarrier2);
    assert(mali_hal_GetInstanceProcAddr(inst, "vkQueueSignalReleaseImageANDROID") ==
           (PFN_vkVoidFunction)mali_vkQueueSignalReleaseImageANDROID);

    PFN_maliAcquireImageANDROID acq_fn =
        (PFN_maliAcquireImageANDROID)mali_vkGetDeviceProcAddr(dev_g615, "vkAcquireImageANDROID");
    assert(acq_fn != NULL);
    assert(acq_fn(dev_g615, MOCK_IMAGE, -1, MOCK_SEM, MOCK_FENCE) == VK_SUCCESS);
    assert(mock.acquire_calls == 1);

    // Device-level vkCmdPipelineBarrier2 hook narrows ALL_COMMANDS barriers before forwarding.
    VkMemoryBarrier2 mem_all = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2,
        .srcStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
        .srcAccessMask = VK_ACCESS_2_MEMORY_WRITE_BIT,
        .dstStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
        .dstAccessMask = VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT,
    };
    VkDependencyInfo dep = {
        .sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO,
        .memoryBarrierCount = 1,
        .pMemoryBarriers = &mem_all,
    };
    PFN_vkCmdPipelineBarrier2 barrier_fn =
        (PFN_vkCmdPipelineBarrier2)mali_vkGetDeviceProcAddr(dev_g615, "vkCmdPipelineBarrier2");
    assert(barrier_fn != NULL);
    barrier_fn(MOCK_CB, &dep);
    assert(mock.barrier_calls == 1);
    assert(mock.last_mem_barriers[0].srcStageMask == MALI_GPU_WORK);

    mali_vkDestroyDevice(dev_g615, NULL);
    mali_vkDestroyInstance(inst, NULL);
    g_sync_merge_fn = NULL;

    // IDROID_VULKAN_DISABLE_MALI_FIX=1 forces clean passthrough even on Mali-G615 hardware.
    mock_reset();
    setenv("IDROID_VULKAN_DISABLE_MALI_FIX", "1", 1);
    inst = VK_NULL_HANDLE;
    assert(mali_vkCreateInstance(&ici, NULL, &inst) == VK_SUCCESS);
    pd_count = 2;
    assert(mali_vkEnumeratePhysicalDevices(inst, &pd_count, pds) == VK_SUCCESS);
    dev_g615 = VK_NULL_HANDLE;
    assert(mali_vkCreateDevice(MOCK_PHYS_G615, &dci, NULL, &dev_g615) == VK_SUCCESS);
    assert(mock.last_created_queue_count == 2U);
    assert(mock.saw_global_prio_ext == 0);
    assert((void*)mali_vkGetDeviceProcAddr(dev_g615, "vkCmdPipelineBarrier2") ==
           (void*)mock_CmdPipelineBarrier2);
    assert((void*)mali_hal_GetInstanceProcAddr(inst, "vkCmdPipelineBarrier2") ==
           (void*)mock_CmdPipelineBarrier2);
    mali_vkDestroyDevice(dev_g615, NULL);
    mali_vkDestroyInstance(inst, NULL);
    unsetenv("IDROID_VULKAN_DISABLE_MALI_FIX");
}

int main(void) {
    test_device_matching();
    test_barrier_narrowing();
    test_queue_clamp_priority_and_wsi_sync();
    return 0;
}
