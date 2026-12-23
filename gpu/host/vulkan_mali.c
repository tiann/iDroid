// SPDX-License-Identifier: GPL-3.0-or-later
// Mali-G615 (ARM proprietary Valhall r44p1+ CSF) compatibility and performance layer for
// libidroid_vulkan.so:
//
// 1. WSI release synchronization: Mali's vkQueueSignalReleaseImageANDROID can stall up to
//    tens of milliseconds per present or return VK_TIMEOUT under 120 Hz load when passed wait
//    semaphores directly across kbase's KCPU sync_file export path. Wait semaphores are drained
//    via an empty vkQueueSubmit signaling an exportable SYNC_FD fence, merged asynchronously
//    with the 0-wait HAL release fence via SYNC_IOC_MERGE.
// 2. Queue serialization and count clamping: exposes 1 queue on Mali-G615 and serializes queue
//    operations with a per-device mutex so window draws and submissions share one ordered queue.
// 3. Global high queue priority: requests VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR when supported, with
//    automatic fallback to default priority if device creation refuses it.
// 4. Barrier narrowing: narrows conservative ALL_COMMANDS synchronization2 barriers to GPU
//    graphics/compute/transfer or shader/attachment scopes and avoids spurious L2 flushes on
//    WAR transitions from read-only image layouts.

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#define VK_NO_PROTOTYPES

#include "vulkan_mali.h"

#include <errno.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#ifdef __ANDROID__
#include <linux/sync_file.h>
#include <sys/ioctl.h>
#ifndef IDROID_MALI_NO_HAL_LOADER
#include <android/dlext.h>
#include <dlfcn.h>
#include <sys/system_properties.h>
#endif
#endif

// IDROID_VK_DRIVER_ID_ARM_PROPRIETARY is defined in vulkan_mali.h.

#ifndef VK_ERROR_INVALID_EXTERNAL_HANDLE
#define VK_ERROR_INVALID_EXTERNAL_HANDLE (-1000072003)
#endif

// Android HAL hwvulkan ABI (matches hardware/hwvulkan.h and hardware/hardware.h).
#define MALI_HW_MODULE_TAG 0x48574d54u
#define MALI_HW_DEVICE_TAG 0x48574454u
#define MALI_HWVULKAN_DEV_API_VERSION_0_1 0x00010000u
#define MALI_HWVULKAN_MODULE_ID "vulkan"
#define MALI_HWVULKAN_DEVICE_0 "vk0"

struct mali_hw_module_t;
struct mali_hw_device_t;

typedef struct {
    int (*open)(const struct mali_hw_module_t* module,
                const char* id,
                struct mali_hw_device_t** device);
} mali_hw_module_methods_t;

typedef struct mali_hw_module_t {
    uint32_t tag;
    uint16_t module_api_version;
    uint16_t hal_api_version;
    const char* id;
    const char* name;
    const char* author;
    mali_hw_module_methods_t* methods;
    void* dso;
#ifdef __LP64__
    uint64_t reserved[32 - 7];
#else
    uint32_t reserved[32 - 7];
#endif
} mali_hw_module_t;

typedef struct mali_hw_device_t {
    uint32_t tag;
    uint32_t version;
    struct mali_hw_module_t* module;
#ifdef __LP64__
    uint64_t reserved[12];
#else
    uint32_t reserved[12];
#endif
    int (*close)(struct mali_hw_device_t* device);
} mali_hw_device_t;

typedef struct {
    mali_hw_module_t common;
} mali_hwvulkan_module_t;

typedef struct {
    mali_hw_device_t common;
    PFN_vkEnumerateInstanceExtensionProperties EnumerateInstanceExtensionProperties;
    PFN_vkCreateInstance CreateInstance;
    PFN_vkGetInstanceProcAddr GetInstanceProcAddr;
} mali_hwvulkan_device_t;

#ifdef __LP64__
_Static_assert(sizeof(mali_hw_module_t) == 0xf8, "hw_module_t 64-bit ABI mismatch");
_Static_assert(sizeof(mali_hwvulkan_device_t) == 0x90, "hwvulkan_device_t 64-bit ABI mismatch");
#endif

typedef VkResult(VKAPI_PTR* PFN_maliQueueSignalReleaseImageANDROID)(
    VkQueue queue,
    uint32_t waitSemaphoreCount,
    const VkSemaphore* pWaitSemaphores,
    VkImage image,
    int* pNativeFenceFd);

typedef struct {
    mali_hwvulkan_device_t wrapped;
    mali_hwvulkan_device_t* real_dev;
} MaliWrappedHwDev;

enum {
    MALI_MAX_INSTANCES = 8,
    MALI_MAX_PHYS = 16,
    MALI_MAX_DEVICES = 16,
    MALI_MAX_QUEUES = 128,
};

typedef struct {
    VkInstance instance;
    PFN_vkGetInstanceProcAddr next_gipa;
    int has_g615;
} MaliInstanceSlot;

typedef struct {
    VkPhysicalDevice phys;
    VkInstance instance;
    int probed;
    int is_g615;
} MaliPhysSlot;

typedef struct {
    VkDevice device;
    VkPhysicalDevice phys;
    int active;
    int ext_fence_fd;
    pthread_mutex_t queue_mu;
    pthread_mutex_t wsi_mu;
    VkFence wsi_export_fence;
    PFN_vkGetDeviceProcAddr next_gdpa;
    PFN_vkDestroyDevice real_destroy_device;
    PFN_vkGetDeviceQueue real_get_device_queue;
    PFN_vkGetDeviceQueue2 real_get_device_queue2;
    PFN_vkQueueSubmit real_queue_submit;
    PFN_vkQueueSubmit2 real_queue_submit2;
    PFN_vkQueueSubmit2KHR real_queue_submit2_khr;
    PFN_vkQueueWaitIdle real_queue_wait_idle;
    PFN_vkDeviceWaitIdle real_device_wait_idle;
    PFN_vkQueueBindSparse real_queue_bind_sparse;
    PFN_vkCreateFence real_create_fence;
    PFN_vkDestroyFence real_destroy_fence;
    PFN_vkResetFences real_reset_fences;
    PFN_vkWaitForFences real_wait_for_fences;
    PFN_vkGetFenceFdKHR real_get_fence_fd_khr;
    PFN_vkVoidFunction real_acquire_image_android;
    PFN_maliQueueSignalReleaseImageANDROID real_signal_release_android;
    PFN_vkCmdPipelineBarrier2 real_cmd_pipeline_barrier2;
    PFN_vkCmdPipelineBarrier2KHR real_cmd_pipeline_barrier2_khr;
} MaliDeviceSlot;

typedef struct {
    VkQueue queue;
    MaliDeviceSlot* slot;
} MaliQueueSlot;

static pthread_mutex_t g_mali_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_once_t g_backend_once = PTHREAD_ONCE_INIT;
static void* g_backend_dl = NULL;
static mali_hwvulkan_module_t* g_backend_hmi = NULL;
static PFN_vkGetInstanceProcAddr g_backend_gipa = NULL;
static PFN_vkGetDeviceProcAddr g_backend_gdpa = NULL;

static MaliInstanceSlot g_instances[MALI_MAX_INSTANCES];
static MaliPhysSlot g_phys[MALI_MAX_PHYS];
static MaliDeviceSlot g_devices[MALI_MAX_DEVICES];
static MaliQueueSlot g_queues[MALI_MAX_QUEUES];
static MaliDeviceSlot* g_fast_device = NULL;
static int g_active_device_count = 0;

// Seam for host tests to exercise SYNC_IOC_MERGE without kernel sync_file descriptors.
static int (*g_sync_merge_fn)(int fd1, int fd2) = NULL;

extern mali_hwvulkan_module_t HMI;

static void mali_log(const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    fputs("libidroid_vulkan: ", stderr);
    vfprintf(stderr, fmt, ap);
    fputc('\n', stderr);
    va_end(ap);
}

static int mali_fix_disabled_by_env(void) {
    const char* disable = getenv("IDROID_VULKAN_DISABLE_MALI_FIX");
    return disable && disable[0] && strcmp(disable, "0") != 0;
}

int idroid_mali_g615_enabled(void) {
    if (mali_fix_disabled_by_env()) return 0;
    const char* explicit_g615 = getenv("IDROID_VULKAN_MALI_G615");
    if (explicit_g615 && explicit_g615[0]) return strcmp(explicit_g615, "0") != 0;
#ifdef __ANDROID__
    return access("/dev/mali0", F_OK) == 0 || access("/dev/mali", F_OK) == 0;
#else
    return 0;
#endif
}

// idroid_is_mali_g615_driver is defined in vulkan_mali.h.

static const VkPipelineStageFlags2 MALI_ALL_SHADERS =
    VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT |
    VK_PIPELINE_STAGE_2_TESSELLATION_CONTROL_SHADER_BIT |
    VK_PIPELINE_STAGE_2_TESSELLATION_EVALUATION_SHADER_BIT |
    VK_PIPELINE_STAGE_2_GEOMETRY_SHADER_BIT |
    VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT |
    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT;

static const VkPipelineStageFlags2 MALI_GPU_WORK =
    VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT |
    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT |
    VK_PIPELINE_STAGE_2_TRANSFER_BIT;

static const VkAccessFlags2 MALI_GPU_WRITE_MASK =
    VK_ACCESS_2_SHADER_WRITE_BIT |
    VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT |
    VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT |
    VK_ACCESS_2_TRANSFER_WRITE_BIT;

static const VkAccessFlags2 MALI_GPU_RW_MASK =
    VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT |
    VK_ACCESS_2_INDEX_READ_BIT |
    VK_ACCESS_2_VERTEX_ATTRIBUTE_READ_BIT |
    VK_ACCESS_2_UNIFORM_READ_BIT |
    VK_ACCESS_2_INPUT_ATTACHMENT_READ_BIT |
    VK_ACCESS_2_SHADER_READ_BIT |
    VK_ACCESS_2_SHADER_WRITE_BIT |
    VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT |
    VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT |
    VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT |
    VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT |
    VK_ACCESS_2_TRANSFER_READ_BIT |
    VK_ACCESS_2_TRANSFER_WRITE_BIT;

static int narrow_image_barrier2(VkImageMemoryBarrier2* im) {
    int changed = 0;
    // Read-only layouts cannot hold dirty writes: eliminate spurious L2 flushes on WAR transitions.
    if ((im->oldLayout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL ||
         im->oldLayout == VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL ||
         im->oldLayout == VK_IMAGE_LAYOUT_READ_ONLY_OPTIMAL) &&
        im->srcStageMask == VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT) {
        im->srcStageMask = (im->oldLayout == VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL)
            ? (MALI_ALL_SHADERS | VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT |
               VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT)
            : MALI_ALL_SHADERS;
        im->srcAccessMask = 0;
        changed = 1;
    } else if ((im->oldLayout == VK_IMAGE_LAYOUT_UNDEFINED ||
                im->oldLayout == VK_IMAGE_LAYOUT_PRESENT_SRC_KHR) &&
               im->srcStageMask == 0 && im->srcAccessMask != 0) {
        im->srcAccessMask = 0;
        changed = 1;
    } else if (im->oldLayout == VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL &&
               im->srcStageMask == VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT) {
        im->srcStageMask = VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT;
        if (im->srcAccessMask == VK_ACCESS_2_MEMORY_WRITE_BIT) {
            im->srcAccessMask = VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT;
        }
        changed = 1;
    }

    if (im->dstStageMask == VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT) {
        if (im->newLayout == VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL) {
            im->dstStageMask = VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT;
            im->dstAccessMask =
                VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT;
            changed = 1;
        } else if (im->newLayout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL ||
                   im->newLayout == VK_IMAGE_LAYOUT_READ_ONLY_OPTIMAL) {
            im->dstStageMask = MALI_ALL_SHADERS;
            im->dstAccessMask =
                VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_INPUT_ATTACHMENT_READ_BIT;
            changed = 1;
        } else if (im->newLayout == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) {
            im->dstStageMask = VK_PIPELINE_STAGE_2_TRANSFER_BIT;
            im->dstAccessMask = VK_ACCESS_2_TRANSFER_WRITE_BIT;
            changed = 1;
        } else if (im->newLayout == VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL) {
            im->dstStageMask = VK_PIPELINE_STAGE_2_TRANSFER_BIT;
            im->dstAccessMask = VK_ACCESS_2_TRANSFER_READ_BIT;
            changed = 1;
        }
    }
    return changed;
}

int idroid_mali_narrow_barrier2(const VkDependencyInfo* src,
                                VkDependencyInfo* out,
                                VkMemoryBarrier2* mem_scratch,
                                uint32_t mem_cap,
                                VkImageMemoryBarrier2* img_scratch,
                                uint32_t img_cap) {
    if (!src || !out) return 0;
    const uint32_t mc = src->memoryBarrierCount;
    const uint32_t ic = src->imageMemoryBarrierCount;
    if ((mc > mem_cap && !mem_scratch) || (ic > img_cap && !img_scratch)) return 0;
    if (mc > mem_cap || ic > img_cap) return 0;

    int modified = 0;
    if (mc > 0 && src->pMemoryBarriers) {
        memcpy(mem_scratch, src->pMemoryBarriers, mc * sizeof(*mem_scratch));
        for (uint32_t k = 0; k < mc; ++k) {
            if (mem_scratch[k].srcStageMask == VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT &&
                mem_scratch[k].dstStageMask == VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT) {
                mem_scratch[k].srcStageMask = MALI_GPU_WORK;
                mem_scratch[k].dstStageMask = MALI_GPU_WORK;
                if (mem_scratch[k].srcAccessMask == VK_ACCESS_2_MEMORY_WRITE_BIT) {
                    mem_scratch[k].srcAccessMask = MALI_GPU_WRITE_MASK;
                }
                if (mem_scratch[k].dstAccessMask ==
                    (VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT)) {
                    mem_scratch[k].dstAccessMask = MALI_GPU_RW_MASK;
                }
                modified = 1;
            }
        }
    }

    if (ic > 0 && src->pImageMemoryBarriers) {
        memcpy(img_scratch, src->pImageMemoryBarriers, ic * sizeof(*img_scratch));
        for (uint32_t k = 0; k < ic; ++k) {
            if (narrow_image_barrier2(&img_scratch[k])) {
                modified = 1;
            }
        }
    }

    if (!modified) return 0;
    *out = *src;
    if (mc > 0 && src->pMemoryBarriers) out->pMemoryBarriers = mem_scratch;
    if (ic > 0 && src->pImageMemoryBarriers) out->pImageMemoryBarriers = img_scratch;
    return 1;
}

static void init_recursive_mutex(pthread_mutex_t* mu) {
    pthread_mutexattr_t attr;
    pthread_mutexattr_init(&attr);
    pthread_mutexattr_settype(&attr, PTHREAD_MUTEX_RECURSIVE);
    pthread_mutex_init(mu, &attr);
    pthread_mutexattr_destroy(&attr);
}

static MaliDeviceSlot* find_device_slot_locked(VkDevice dev) {
    for (int i = 0; i < MALI_MAX_DEVICES; ++i) {
        if (g_devices[i].device == dev) return &g_devices[i];
    }
    return NULL;
}

static MaliDeviceSlot* find_device_for_queue(VkQueue queue) {
    MaliDeviceSlot* found = NULL;
    pthread_mutex_lock(&g_mali_mu);
    for (int i = 0; i < MALI_MAX_QUEUES; ++i) {
        if (g_queues[i].queue == queue) {
            found = g_queues[i].slot;
            break;
        }
    }
    pthread_mutex_unlock(&g_mali_mu);
    return found ? found : __atomic_load_n(&g_fast_device, __ATOMIC_ACQUIRE);
}

static void register_queue_locked(MaliDeviceSlot* slot, VkQueue queue) {
    if (!slot || !queue) return;
    int empty = -1;
    for (int i = 0; i < MALI_MAX_QUEUES; ++i) {
        if (g_queues[i].queue == queue) {
            g_queues[i].slot = slot;
            return;
        }
        if (empty < 0 && !g_queues[i].queue) empty = i;
    }
    if (empty >= 0) {
        g_queues[empty].queue = queue;
        g_queues[empty].slot = slot;
    }
}

static VkInstance instance_for_phys(VkPhysicalDevice phys) {
    VkInstance inst = VK_NULL_HANDLE;
    pthread_mutex_lock(&g_mali_mu);
    for (int i = 0; i < MALI_MAX_PHYS; ++i) {
        if (g_phys[i].phys == phys) {
            inst = g_phys[i].instance;
            break;
        }
    }
    if (!inst) {
        for (int i = 0; i < MALI_MAX_INSTANCES; ++i) {
            if (g_instances[i].instance) {
                inst = g_instances[i].instance;
                break;
            }
        }
    }
    pthread_mutex_unlock(&g_mali_mu);
    return inst;
}

static PFN_vkGetInstanceProcAddr gipa_for_instance(VkInstance inst) {
    PFN_vkGetInstanceProcAddr gipa = NULL;
    pthread_mutex_lock(&g_mali_mu);
    if (inst) {
        for (int i = 0; i < MALI_MAX_INSTANCES; ++i) {
            if (g_instances[i].instance == inst) {
                gipa = g_instances[i].next_gipa;
                break;
            }
        }
    }
    pthread_mutex_unlock(&g_mali_mu);
    return gipa ? gipa : g_backend_gipa;
}

static PFN_vkVoidFunction resolve_instance_fn(VkInstance inst, const char* name) {
    if (!inst) {
        pthread_mutex_lock(&g_mali_mu);
        for (int i = 0; i < MALI_MAX_INSTANCES; ++i) {
            if (g_instances[i].instance) {
                inst = g_instances[i].instance;
                break;
            }
        }
        pthread_mutex_unlock(&g_mali_mu);
    }
    PFN_vkGetInstanceProcAddr gipa = gipa_for_instance(inst);
    return gipa ? gipa(inst, name) : NULL;
}

static PFN_vkVoidFunction resolve_dev_fn(PFN_vkGetDeviceProcAddr gdpa,
                                         VkDevice dev,
                                         VkInstance inst,
                                         const char* name) {
    PFN_vkVoidFunction fn = gdpa ? gdpa(dev, name) : NULL;
    if (!fn && inst) fn = resolve_instance_fn(inst, name);
    return fn;
}

static int probe_phys_is_g615(VkPhysicalDevice phys) {
    pthread_mutex_lock(&g_mali_mu);
    for (int i = 0; i < MALI_MAX_PHYS; ++i) {
        if (g_phys[i].phys == phys && g_phys[i].probed) {
            int cached = g_phys[i].is_g615;
            pthread_mutex_unlock(&g_mali_mu);
            return cached;
        }
    }
    pthread_mutex_unlock(&g_mali_mu);

    VkInstance inst = instance_for_phys(phys);
    PFN_vkGetPhysicalDeviceProperties2 gp2 =
        (PFN_vkGetPhysicalDeviceProperties2)resolve_instance_fn(inst, "vkGetPhysicalDeviceProperties2");
    PFN_vkGetPhysicalDeviceProperties gp =
        (PFN_vkGetPhysicalDeviceProperties)resolve_instance_fn(inst, "vkGetPhysicalDeviceProperties");

    VkPhysicalDeviceDriverProperties drv = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES,
    };
    VkPhysicalDeviceProperties2 props2 = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2,
        .pNext = &drv,
    };
    const VkPhysicalDeviceDriverProperties* drv_ptr = NULL;
    if (gp2) {
        gp2(phys, &props2);
        drv_ptr = &drv;
    } else if (gp) {
        gp(phys, &props2.properties);
    } else {
        return 0;
    }

    int is_g615 =
        mali_fix_disabled_by_env() ? 0 : idroid_is_mali_g615_driver(&props2.properties, drv_ptr);

    pthread_mutex_lock(&g_mali_mu);
    int slot = -1;
    for (int i = 0; i < MALI_MAX_PHYS; ++i) {
        if (g_phys[i].phys == phys) {
            slot = i;
            break;
        }
        if (slot < 0 && !g_phys[i].phys) slot = i;
    }
    if (slot >= 0) {
        g_phys[slot].phys = phys;
        if (!g_phys[slot].instance) g_phys[slot].instance = inst;
        g_phys[slot].probed = 1;
        g_phys[slot].is_g615 = is_g615;
    }
    if (is_g615 && inst) {
        for (int i = 0; i < MALI_MAX_INSTANCES; ++i) {
            if (g_instances[i].instance == inst) {
                g_instances[i].has_g615 = 1;
                break;
            }
        }
    }
    pthread_mutex_unlock(&g_mali_mu);

    if (is_g615) {
        mali_log("Mali-G615 driver active for %s (vendor=0x%x, dev=0x%x, driver=0x%x)",
                 props2.properties.deviceName, props2.properties.vendorID,
                 props2.properties.deviceID, props2.properties.driverVersion);
    }
    return is_g615;
}

static int has_native_extension(VkPhysicalDevice phys, const char* target) {
    VkInstance inst = instance_for_phys(phys);
    PFN_vkEnumerateDeviceExtensionProperties enum_ext =
        (PFN_vkEnumerateDeviceExtensionProperties)resolve_instance_fn(
            inst, "vkEnumerateDeviceExtensionProperties");
    if (!enum_ext || !target) return 0;
    uint32_t count = 0;
    if (enum_ext(phys, NULL, &count, NULL) != VK_SUCCESS || count == 0) return 0;
    VkExtensionProperties* exts = malloc(count * sizeof(*exts));
    if (!exts) return 0;
    int found = 0;
    if (enum_ext(phys, NULL, &count, exts) == VK_SUCCESS) {
        for (uint32_t i = 0; i < count; ++i) {
            if (strcmp(exts[i].extensionName, target) == 0) {
                found = 1;
                break;
            }
        }
    }
    free(exts);
    return found;
}

static int ext_list_contains(const char* const* list, uint32_t count, const char* target) {
    if (!list || !target) return 0;
    for (uint32_t i = 0; i < count; ++i) {
        if (list[i] && strcmp(list[i], target) == 0) return 1;
    }
    return 0;
}

static int pnext_has_stype(const void* pnext, VkStructureType stype) {
    for (const VkBaseInStructure* cur = (const VkBaseInStructure*)pnext; cur; cur = cur->pNext) {
        if (cur->sType == stype) return 1;
    }
    return 0;
}

static int sync_fd_merge(int fd1, int fd2) {
    if (g_sync_merge_fn) return g_sync_merge_fn(fd1, fd2);
#ifdef __ANDROID__
    struct sync_merge_data smd;
    memset(&smd, 0, sizeof(smd));
    snprintf(smd.name, sizeof(smd.name), "idroid-wsi");
    smd.fd2 = fd2;
    if (ioctl(fd1, SYNC_IOC_MERGE, &smd) == 0 && smd.fence >= 0) {
        return smd.fence;
    }
#else
    (void)fd1;
    (void)fd2;
#endif
    return -1;
}

// ---- Wrapped Vulkan API hooks ----

static VkResult VKAPI_CALL mali_vkEnumeratePhysicalDevices(VkInstance instance,
                                                          uint32_t* pPhysicalDeviceCount,
                                                          VkPhysicalDevice* pPhysicalDevices) {
    PFN_vkEnumeratePhysicalDevices real_fn =
        (PFN_vkEnumeratePhysicalDevices)resolve_instance_fn(instance, "vkEnumeratePhysicalDevices");
    if (!real_fn) return VK_ERROR_INITIALIZATION_FAILED;
    VkResult rc = real_fn(instance, pPhysicalDeviceCount, pPhysicalDevices);
    if ((rc == VK_SUCCESS || rc == VK_INCOMPLETE) && pPhysicalDeviceCount && pPhysicalDevices) {
        pthread_mutex_lock(&g_mali_mu);
        for (uint32_t i = 0; i < *pPhysicalDeviceCount; ++i) {
            int slot = -1;
            for (int j = 0; j < MALI_MAX_PHYS; ++j) {
                if (g_phys[j].phys == pPhysicalDevices[i]) {
                    slot = j;
                    break;
                }
                if (slot < 0 && !g_phys[j].phys) slot = j;
            }
            if (slot >= 0) {
                g_phys[slot].phys = pPhysicalDevices[i];
                g_phys[slot].instance = instance;
            }
        }
        pthread_mutex_unlock(&g_mali_mu);
        for (uint32_t i = 0; i < *pPhysicalDeviceCount; ++i) {
            probe_phys_is_g615(pPhysicalDevices[i]);
        }
    }
    return rc;
}

static void VKAPI_CALL mali_vkGetPhysicalDeviceQueueFamilyProperties(
    VkPhysicalDevice physicalDevice,
    uint32_t* pCount,
    VkQueueFamilyProperties* pProps) {
    VkInstance inst = instance_for_phys(physicalDevice);
    PFN_vkGetPhysicalDeviceQueueFamilyProperties real_fn =
        (PFN_vkGetPhysicalDeviceQueueFamilyProperties)resolve_instance_fn(
            inst, "vkGetPhysicalDeviceQueueFamilyProperties");
    if (!real_fn) return;
    real_fn(physicalDevice, pCount, pProps);
    if (pProps && pCount && probe_phys_is_g615(physicalDevice)) {
        for (uint32_t i = 0; i < *pCount; ++i) {
            if (pProps[i].queueCount > 1U) pProps[i].queueCount = 1U;
        }
    }
}

static void clamp_queue_family_props2(VkPhysicalDevice physicalDevice,
                                      uint32_t* pCount,
                                      VkQueueFamilyProperties2* pProps,
                                      const char* fn_name) {
    VkInstance inst = instance_for_phys(physicalDevice);
    PFN_vkGetPhysicalDeviceQueueFamilyProperties2 real_fn =
        (PFN_vkGetPhysicalDeviceQueueFamilyProperties2)resolve_instance_fn(inst, fn_name);
    if (!real_fn && strcmp(fn_name, "vkGetPhysicalDeviceQueueFamilyProperties2KHR") == 0) {
        real_fn = (PFN_vkGetPhysicalDeviceQueueFamilyProperties2)resolve_instance_fn(
            inst, "vkGetPhysicalDeviceQueueFamilyProperties2");
    }
    if (!real_fn) return;
    real_fn(physicalDevice, pCount, pProps);
    if (pProps && pCount && probe_phys_is_g615(physicalDevice)) {
        for (uint32_t i = 0; i < *pCount; ++i) {
            if (pProps[i].queueFamilyProperties.queueCount > 1U) {
                pProps[i].queueFamilyProperties.queueCount = 1U;
            }
        }
    }
}

static void VKAPI_CALL mali_vkGetPhysicalDeviceQueueFamilyProperties2(
    VkPhysicalDevice physicalDevice,
    uint32_t* pCount,
    VkQueueFamilyProperties2* pProps) {
    clamp_queue_family_props2(
        physicalDevice, pCount, pProps, "vkGetPhysicalDeviceQueueFamilyProperties2");
}

static void VKAPI_CALL mali_vkGetPhysicalDeviceQueueFamilyProperties2KHR(
    VkPhysicalDevice physicalDevice,
    uint32_t* pCount,
    VkQueueFamilyProperties2* pProps) {
    clamp_queue_family_props2(
        physicalDevice, pCount, pProps, "vkGetPhysicalDeviceQueueFamilyProperties2KHR");
}

static VkResult VKAPI_CALL mali_vkCreateInstance(const VkInstanceCreateInfo* pCreateInfo,
                                                const VkAllocationCallbacks* pAllocator,
                                                VkInstance* pInstance) {
    PFN_vkCreateInstance real_fn =
        (PFN_vkCreateInstance)resolve_instance_fn(VK_NULL_HANDLE, "vkCreateInstance");
    if (!real_fn) return VK_ERROR_INITIALIZATION_FAILED;
    VkResult rc = real_fn(pCreateInfo, pAllocator, pInstance);
    if (rc == VK_SUCCESS && pInstance && *pInstance) {
        pthread_mutex_lock(&g_mali_mu);
        for (int i = 0; i < MALI_MAX_INSTANCES; ++i) {
            if (!g_instances[i].instance) {
                g_instances[i].instance = *pInstance;
                g_instances[i].next_gipa = g_backend_gipa;
                g_instances[i].has_g615 = 0;
                break;
            }
        }
        pthread_mutex_unlock(&g_mali_mu);
        if (!g_backend_gdpa && g_backend_gipa) {
            g_backend_gdpa = (PFN_vkGetDeviceProcAddr)g_backend_gipa(*pInstance, "vkGetDeviceProcAddr");
        }
    }
    return rc;
}

static void VKAPI_CALL mali_vkDestroyInstance(VkInstance instance,
                                            const VkAllocationCallbacks* pAllocator) {
    PFN_vkDestroyInstance real_fn =
        (PFN_vkDestroyInstance)resolve_instance_fn(instance, "vkDestroyInstance");
    pthread_mutex_lock(&g_mali_mu);
    for (int i = 0; i < MALI_MAX_INSTANCES; ++i) {
        if (g_instances[i].instance == instance) {
            memset(&g_instances[i], 0, sizeof(g_instances[i]));
        }
    }
    for (int i = 0; i < MALI_MAX_PHYS; ++i) {
        if (g_phys[i].instance == instance) {
            memset(&g_phys[i], 0, sizeof(g_phys[i]));
        }
    }
    pthread_mutex_unlock(&g_mali_mu);
    if (real_fn) real_fn(instance, pAllocator);
}

static VkResult VKAPI_CALL mali_vkCreateDevice(VkPhysicalDevice physicalDevice,
                                              const VkDeviceCreateInfo* pCreateInfo,
                                              const VkAllocationCallbacks* pAllocator,
                                              VkDevice* pDevice) {
    VkInstance inst = instance_for_phys(physicalDevice);
    PFN_vkCreateDevice real_fn =
        (PFN_vkCreateDevice)resolve_instance_fn(inst, "vkCreateDevice");
    if (!real_fn || !pCreateInfo) return VK_ERROR_INITIALIZATION_FAILED;

    const int active = probe_phys_is_g615(physicalDevice);
    int ext_fence_fd = 0;
    VkResult rc;

    if (!active) {
        rc = real_fn(physicalDevice, pCreateInfo, pAllocator, pDevice);
    } else {
        ext_fence_fd = has_native_extension(physicalDevice, VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME);
        const int ext_fence =
            ext_fence_fd && has_native_extension(physicalDevice, VK_KHR_EXTERNAL_FENCE_EXTENSION_NAME);
        const int high_prio =
            has_native_extension(physicalDevice, VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME);

        VkDeviceCreateInfo mod_ci = *pCreateInfo;
        const char** exts =
            calloc(pCreateInfo->enabledExtensionCount + 3U, sizeof(*exts));
        if (!exts) return VK_ERROR_OUT_OF_HOST_MEMORY;
        uint32_t out_n = 0;
        if (pCreateInfo->enabledExtensionCount > 0 && pCreateInfo->ppEnabledExtensionNames) {
            memcpy(exts, pCreateInfo->ppEnabledExtensionNames,
                   pCreateInfo->enabledExtensionCount * sizeof(*exts));
            out_n = pCreateInfo->enabledExtensionCount;
        }
        if (ext_fence && !ext_list_contains(exts, out_n, VK_KHR_EXTERNAL_FENCE_EXTENSION_NAME)) {
            exts[out_n++] = VK_KHR_EXTERNAL_FENCE_EXTENSION_NAME;
        }
        if (ext_fence_fd && !ext_list_contains(exts, out_n, VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME)) {
            exts[out_n++] = VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME;
        }
        uint32_t prio_idx = UINT32_MAX;
        if (high_prio && !ext_list_contains(exts, out_n, VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME)) {
            prio_idx = out_n;
            exts[out_n++] = VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME;
        }
        mod_ci.enabledExtensionCount = out_n;
        mod_ci.ppEnabledExtensionNames = exts;

        VkDeviceQueueCreateInfo* mod_qcis = NULL;
        VkDeviceQueueGlobalPriorityCreateInfoKHR* mod_qprios = NULL;
        if (pCreateInfo->queueCreateInfoCount > 0 && pCreateInfo->pQueueCreateInfos) {
            mod_qcis = malloc(pCreateInfo->queueCreateInfoCount * sizeof(*mod_qcis));
            mod_qprios = calloc(pCreateInfo->queueCreateInfoCount, sizeof(*mod_qprios));
            if (mod_qcis && mod_qprios) {
                memcpy(mod_qcis, pCreateInfo->pQueueCreateInfos,
                       pCreateInfo->queueCreateInfoCount * sizeof(*mod_qcis));
                for (uint32_t i = 0; i < pCreateInfo->queueCreateInfoCount; ++i) {
                    if (mod_qcis[i].queueCount > 1U) mod_qcis[i].queueCount = 1U;
                    if (high_prio &&
                        !pnext_has_stype(
                            mod_qcis[i].pNext,
                            VK_STRUCTURE_TYPE_DEVICE_QUEUE_GLOBAL_PRIORITY_CREATE_INFO_KHR)) {
                        mod_qprios[i].sType =
                            VK_STRUCTURE_TYPE_DEVICE_QUEUE_GLOBAL_PRIORITY_CREATE_INFO_KHR;
                        mod_qprios[i].pNext = mod_qcis[i].pNext;
                        mod_qprios[i].globalPriority = VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR;
                        mod_qcis[i].pNext = &mod_qprios[i];
                    }
                }
                mod_ci.pQueueCreateInfos = mod_qcis;
            } else {
                free(mod_qcis);
                free(mod_qprios);
                mod_qcis = NULL;
                mod_qprios = NULL;
            }
        }

        rc = real_fn(physicalDevice, &mod_ci, pAllocator, pDevice);
        if (rc != VK_SUCCESS && high_prio && mod_qcis) {
            for (uint32_t i = 0; i < pCreateInfo->queueCreateInfoCount; ++i) {
                mod_qcis[i].pNext = pCreateInfo->pQueueCreateInfos[i].pNext;
            }
            if (prio_idx != UINT32_MAX && prio_idx == out_n - 1U) {
                mod_ci.enabledExtensionCount = out_n - 1U;
            }
            rc = real_fn(physicalDevice, &mod_ci, pAllocator, pDevice);
        }

        free(mod_qprios);
        free(mod_qcis);
        free(exts);
    }

    if (rc == VK_SUCCESS && pDevice && *pDevice) {
        VkDevice dev = *pDevice;
        PFN_vkGetDeviceProcAddr gdpa = g_backend_gdpa
            ? g_backend_gdpa
            : (PFN_vkGetDeviceProcAddr)resolve_instance_fn(inst, "vkGetDeviceProcAddr");
        if (gdpa && !g_backend_gdpa) g_backend_gdpa = gdpa;

        // Resolve driver entrypoints outside g_mali_mu because resolve_dev_fn falls back to
        // resolve_instance_fn -> gipa_for_instance, which acquires g_mali_mu.
        MaliDeviceSlot tmp;
        memset(&tmp, 0, sizeof(tmp));
        tmp.device = dev;
        tmp.phys = physicalDevice;
        tmp.active = active;
        tmp.ext_fence_fd = ext_fence_fd;
        tmp.next_gdpa = gdpa;
        tmp.real_destroy_device =
            (PFN_vkDestroyDevice)resolve_dev_fn(gdpa, dev, inst, "vkDestroyDevice");
        if (active) {
            tmp.real_get_device_queue =
                (PFN_vkGetDeviceQueue)resolve_dev_fn(gdpa, dev, inst, "vkGetDeviceQueue");
            tmp.real_get_device_queue2 =
                (PFN_vkGetDeviceQueue2)resolve_dev_fn(gdpa, dev, inst, "vkGetDeviceQueue2");
            tmp.real_queue_submit =
                (PFN_vkQueueSubmit)resolve_dev_fn(gdpa, dev, inst, "vkQueueSubmit");
            tmp.real_queue_submit2 =
                (PFN_vkQueueSubmit2)resolve_dev_fn(gdpa, dev, inst, "vkQueueSubmit2");
            tmp.real_queue_submit2_khr =
                (PFN_vkQueueSubmit2KHR)resolve_dev_fn(gdpa, dev, inst, "vkQueueSubmit2KHR");
            tmp.real_queue_wait_idle =
                (PFN_vkQueueWaitIdle)resolve_dev_fn(gdpa, dev, inst, "vkQueueWaitIdle");
            tmp.real_device_wait_idle =
                (PFN_vkDeviceWaitIdle)resolve_dev_fn(gdpa, dev, inst, "vkDeviceWaitIdle");
            tmp.real_queue_bind_sparse =
                (PFN_vkQueueBindSparse)resolve_dev_fn(gdpa, dev, inst, "vkQueueBindSparse");
            tmp.real_create_fence =
                (PFN_vkCreateFence)resolve_dev_fn(gdpa, dev, inst, "vkCreateFence");
            tmp.real_destroy_fence =
                (PFN_vkDestroyFence)resolve_dev_fn(gdpa, dev, inst, "vkDestroyFence");
            tmp.real_reset_fences =
                (PFN_vkResetFences)resolve_dev_fn(gdpa, dev, inst, "vkResetFences");
            tmp.real_wait_for_fences =
                (PFN_vkWaitForFences)resolve_dev_fn(gdpa, dev, inst, "vkWaitForFences");
            tmp.real_get_fence_fd_khr =
                (PFN_vkGetFenceFdKHR)resolve_dev_fn(gdpa, dev, inst, "vkGetFenceFdKHR");
            tmp.real_acquire_image_android =
                resolve_dev_fn(gdpa, dev, inst, "vkAcquireImageANDROID");
            tmp.real_signal_release_android =
                (PFN_maliQueueSignalReleaseImageANDROID)resolve_dev_fn(
                    gdpa, dev, inst, "vkQueueSignalReleaseImageANDROID");
            tmp.real_cmd_pipeline_barrier2 =
                (PFN_vkCmdPipelineBarrier2)resolve_dev_fn(
                    gdpa, dev, inst, "vkCmdPipelineBarrier2");
            tmp.real_cmd_pipeline_barrier2_khr =
                (PFN_vkCmdPipelineBarrier2KHR)resolve_dev_fn(
                    gdpa, dev, inst, "vkCmdPipelineBarrier2KHR");
        }

        pthread_mutex_lock(&g_mali_mu);
        for (int i = 0; i < MALI_MAX_DEVICES; ++i) {
            if (g_devices[i].device) continue;
            MaliDeviceSlot* s = &g_devices[i];
            *s = tmp;
            init_recursive_mutex(&s->queue_mu);
            pthread_mutex_init(&s->wsi_mu, NULL);
            if (active) {
                int n = __atomic_add_fetch(&g_active_device_count, 1, __ATOMIC_ACQ_REL);
                __atomic_store_n(&g_fast_device, n == 1 ? s : NULL, __ATOMIC_RELEASE);
            }
            break;
        }
        pthread_mutex_unlock(&g_mali_mu);
    }
    return rc;
}

static void VKAPI_CALL mali_vkDestroyDevice(VkDevice device,
                                            const VkAllocationCallbacks* pAllocator) {
    pthread_mutex_lock(&g_mali_mu);
    MaliDeviceSlot* s = find_device_slot_locked(device);
    if (!s) {
        pthread_mutex_unlock(&g_mali_mu);
        return;
    }
    const int was_active = s->active;
    const VkFence wsi_fence = s->wsi_export_fence;
    const PFN_vkDestroyFence destroy_fence = s->real_destroy_fence;
    const PFN_vkDestroyDevice destroy_device = s->real_destroy_device;
    if (was_active) {
        int n = __atomic_sub_fetch(&g_active_device_count, 1, __ATOMIC_ACQ_REL);
        MaliDeviceSlot* only = NULL;
        if (n == 1) {
            for (int i = 0; i < MALI_MAX_DEVICES; ++i) {
                if (&g_devices[i] != s && g_devices[i].device && g_devices[i].active) {
                    only = &g_devices[i];
                    break;
                }
            }
        }
        __atomic_store_n(&g_fast_device, only, __ATOMIC_RELEASE);
    }
    for (int i = 0; i < MALI_MAX_QUEUES; ++i) {
        if (g_queues[i].slot == s) {
            g_queues[i].queue = VK_NULL_HANDLE;
            g_queues[i].slot = NULL;
        }
    }
    pthread_mutex_destroy(&s->wsi_mu);
    pthread_mutex_destroy(&s->queue_mu);
    memset(s, 0, sizeof(*s));
    pthread_mutex_unlock(&g_mali_mu);

    if (wsi_fence && destroy_fence) {
        destroy_fence(device, wsi_fence, NULL);
    }
    if (destroy_device) {
        destroy_device(device, pAllocator);
    }
}

static void VKAPI_CALL mali_vkGetDeviceQueue(VkDevice device,
                                            uint32_t queueFamilyIndex,
                                            uint32_t queueIndex,
                                            VkQueue* pQueue) {
    pthread_mutex_lock(&g_mali_mu);
    MaliDeviceSlot* s = find_device_slot_locked(device);
    pthread_mutex_unlock(&g_mali_mu);
    if (!s || !s->real_get_device_queue || !pQueue) return;

    uint32_t idx = (s->active && queueIndex > 0U) ? 0U : queueIndex;
    s->real_get_device_queue(device, queueFamilyIndex, idx, pQueue);
    if (*pQueue) {
        pthread_mutex_lock(&g_mali_mu);
        register_queue_locked(s, *pQueue);
        pthread_mutex_unlock(&g_mali_mu);
    }
}

static void VKAPI_CALL mali_vkGetDeviceQueue2(VkDevice device,
                                             const VkDeviceQueueInfo2* pQueueInfo,
                                             VkQueue* pQueue) {
    pthread_mutex_lock(&g_mali_mu);
    MaliDeviceSlot* s = find_device_slot_locked(device);
    pthread_mutex_unlock(&g_mali_mu);
    if (!s || !s->real_get_device_queue2 || !pQueueInfo || !pQueue) return;

    VkDeviceQueueInfo2 mod = *pQueueInfo;
    if (s->active && mod.queueIndex > 0U) mod.queueIndex = 0U;
    s->real_get_device_queue2(device, &mod, pQueue);
    if (*pQueue) {
        pthread_mutex_lock(&g_mali_mu);
        register_queue_locked(s, *pQueue);
        pthread_mutex_unlock(&g_mali_mu);
    }
}

static VkResult VKAPI_CALL mali_vkQueueSubmit(VkQueue queue,
                                              uint32_t submitCount,
                                              const VkSubmitInfo* pSubmits,
                                              VkFence fence) {
    MaliDeviceSlot* s = find_device_for_queue(queue);
    if (!s || !s->real_queue_submit) return VK_ERROR_INITIALIZATION_FAILED;
    if (!s->active) return s->real_queue_submit(queue, submitCount, pSubmits, fence);

    pthread_mutex_lock(&s->queue_mu);
    VkResult rc = s->real_queue_submit(queue, submitCount, pSubmits, fence);
    pthread_mutex_unlock(&s->queue_mu);
    return rc;
}

static VkResult mali_queue_submit2_common(VkQueue queue,
                                          uint32_t submitCount,
                                          const VkSubmitInfo2* pSubmits,
                                          VkFence fence,
                                          int is_khr) {
    MaliDeviceSlot* s = find_device_for_queue(queue);
    PFN_vkQueueSubmit2 fn = NULL;
    if (s) {
        fn = is_khr
            ? (s->real_queue_submit2_khr ? (PFN_vkQueueSubmit2)s->real_queue_submit2_khr
                                         : s->real_queue_submit2)
            : (s->real_queue_submit2 ? s->real_queue_submit2
                                     : (PFN_vkQueueSubmit2)s->real_queue_submit2_khr);
    }
    if (!s || !fn) return VK_ERROR_INITIALIZATION_FAILED;
    if (!s->active) return fn(queue, submitCount, pSubmits, fence);

    pthread_mutex_lock(&s->queue_mu);
    VkResult rc = fn(queue, submitCount, pSubmits, fence);
    pthread_mutex_unlock(&s->queue_mu);
    return rc;
}

static VkResult VKAPI_CALL mali_vkQueueSubmit2(VkQueue queue,
                                               uint32_t submitCount,
                                               const VkSubmitInfo2* pSubmits,
                                               VkFence fence) {
    return mali_queue_submit2_common(queue, submitCount, pSubmits, fence, 0);
}

static VkResult VKAPI_CALL mali_vkQueueSubmit2KHR(VkQueue queue,
                                                  uint32_t submitCount,
                                                  const VkSubmitInfo2* pSubmits,
                                                  VkFence fence) {
    return mali_queue_submit2_common(queue, submitCount, pSubmits, fence, 1);
}

static VkResult VKAPI_CALL mali_vkQueueWaitIdle(VkQueue queue) {
    MaliDeviceSlot* s = find_device_for_queue(queue);
    if (!s || !s->real_queue_wait_idle) return VK_ERROR_INITIALIZATION_FAILED;
    if (!s->active) return s->real_queue_wait_idle(queue);

    pthread_mutex_lock(&s->queue_mu);
    VkResult rc = s->real_queue_wait_idle(queue);
    pthread_mutex_unlock(&s->queue_mu);
    return rc;
}

static VkResult VKAPI_CALL mali_vkDeviceWaitIdle(VkDevice device) {
    pthread_mutex_lock(&g_mali_mu);
    MaliDeviceSlot* s = find_device_slot_locked(device);
    pthread_mutex_unlock(&g_mali_mu);
    if (!s || !s->real_device_wait_idle) return VK_ERROR_INITIALIZATION_FAILED;
    if (!s->active) return s->real_device_wait_idle(device);

    pthread_mutex_lock(&s->queue_mu);
    VkResult rc = s->real_device_wait_idle(device);
    pthread_mutex_unlock(&s->queue_mu);
    return rc;
}

static VkResult VKAPI_CALL mali_vkQueueBindSparse(VkQueue queue,
                                                  uint32_t bindInfoCount,
                                                  const VkBindSparseInfo* pBindInfo,
                                                  VkFence fence) {
    MaliDeviceSlot* s = find_device_for_queue(queue);
    if (!s || !s->real_queue_bind_sparse) return VK_ERROR_INITIALIZATION_FAILED;
    if (!s->active) return s->real_queue_bind_sparse(queue, bindInfoCount, pBindInfo, fence);

    pthread_mutex_lock(&s->queue_mu);
    VkResult rc = s->real_queue_bind_sparse(queue, bindInfoCount, pBindInfo, fence);
    pthread_mutex_unlock(&s->queue_mu);
    return rc;
}

typedef VkResult(VKAPI_PTR* PFN_maliAcquireImageANDROID)(
    VkDevice device,
    VkImage image,
    int nativeFenceFd,
    VkSemaphore semaphore,
    VkFence fence);

static VkResult VKAPI_PTR mali_vkAcquireImageANDROID(VkDevice device,
                                                     VkImage image,
                                                     int nativeFenceFd,
                                                     VkSemaphore semaphore,
                                                     VkFence fence) {
    pthread_mutex_lock(&g_mali_mu);
    MaliDeviceSlot* s = find_device_slot_locked(device);
    pthread_mutex_unlock(&g_mali_mu);
    if (!s || !s->real_acquire_image_android) return VK_ERROR_INITIALIZATION_FAILED;
    PFN_maliAcquireImageANDROID real_fn =
        (PFN_maliAcquireImageANDROID)s->real_acquire_image_android;
    if (!s->active) return real_fn(device, image, nativeFenceFd, semaphore, fence);

    pthread_mutex_lock(&s->queue_mu);
    VkResult rc = real_fn(device, image, nativeFenceFd, semaphore, fence);
    pthread_mutex_unlock(&s->queue_mu);
    return rc;
}

static VkResult VKAPI_CALL mali_vkQueueSignalReleaseImageANDROID(
    VkQueue queue,
    uint32_t waitSemaphoreCount,
    const VkSemaphore* pWaitSemaphores,
    VkImage image,
    int* pNativeFenceFd) {
    MaliDeviceSlot* s = find_device_for_queue(queue);
    if (!s || !s->real_signal_release_android) return VK_ERROR_INITIALIZATION_FAILED;
    if (!s->active) {
        return s->real_signal_release_android(
            queue, waitSemaphoreCount, pWaitSemaphores, image, pNativeFenceFd);
    }

    if (waitSemaphoreCount > 0U && pWaitSemaphores && pNativeFenceFd &&
        s->ext_fence_fd && s->real_queue_submit && s->real_create_fence &&
        s->real_reset_fences && s->real_get_fence_fd_khr) {
        pthread_mutex_lock(&s->wsi_mu);
        if (!s->wsi_export_fence) {
            VkExportFenceCreateInfo exp = {
                .sType = VK_STRUCTURE_TYPE_EXPORT_FENCE_CREATE_INFO,
                .handleTypes = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT,
            };
            VkFenceCreateInfo fci = {
                .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO,
                .pNext = &exp,
            };
            s->real_create_fence(s->device, &fci, NULL, &s->wsi_export_fence);
        }

        if (s->wsi_export_fence) {
            VkPipelineStageFlags stack_stages[16];
            VkPipelineStageFlags* stages = stack_stages;
            if (waitSemaphoreCount > 16U) {
                stages = malloc(waitSemaphoreCount * sizeof(*stages));
                if (!stages) {
                    pthread_mutex_unlock(&s->wsi_mu);
                    goto fallback_direct;
                }
            }
            for (uint32_t i = 0; i < waitSemaphoreCount; ++i) {
                stages[i] = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
            }
            VkSubmitInfo si = {
                .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
                .waitSemaphoreCount = waitSemaphoreCount,
                .pWaitSemaphores = pWaitSemaphores,
                .pWaitDstStageMask = stages,
            };

            int export_fd = -1;
            int driver_fd = -1;
            pthread_mutex_lock(&s->queue_mu);
            s->real_reset_fences(s->device, 1U, &s->wsi_export_fence);
            VkResult sub_rc = s->real_queue_submit(queue, 1U, &si, s->wsi_export_fence);
            if (stages != stack_stages) free(stages);

            if (sub_rc != VK_SUCCESS) {
                // Submit did not consume pWaitSemaphores; pass them straight to the HAL.
                VkResult rel_rc = s->real_signal_release_android(
                    queue, waitSemaphoreCount, pWaitSemaphores, image, pNativeFenceFd);
                pthread_mutex_unlock(&s->queue_mu);
                pthread_mutex_unlock(&s->wsi_mu);
                return rel_rc;
            }

            VkFenceGetFdInfoKHR fgi = {
                .sType = VK_STRUCTURE_TYPE_FENCE_GET_FD_INFO_KHR,
                .fence = s->wsi_export_fence,
                .handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT,
            };
            VkResult fd_rc = s->real_get_fence_fd_khr(s->device, &fgi, &export_fd);
            if (fd_rc != VK_SUCCESS || export_fd < 0) {
                // Semaphores were already consumed: drain export fence before 0-wait release.
                if (s->real_wait_for_fences) {
                    s->real_wait_for_fences(s->device, 1U, &s->wsi_export_fence, VK_TRUE, 3000000000ULL);
                }
                VkResult rel_rc =
                    s->real_signal_release_android(queue, 0U, NULL, image, pNativeFenceFd);
                pthread_mutex_unlock(&s->queue_mu);
                pthread_mutex_unlock(&s->wsi_mu);
                return rel_rc;
            }

            VkResult rel_rc = s->real_signal_release_android(queue, 0U, NULL, image, &driver_fd);
            pthread_mutex_unlock(&s->queue_mu);
            pthread_mutex_unlock(&s->wsi_mu);

            if (rel_rc != VK_SUCCESS) {
                close(export_fd);
                return rel_rc;
            }
            if (driver_fd < 0) {
                *pNativeFenceFd = export_fd;
                return VK_SUCCESS;
            }
            int merged = sync_fd_merge(export_fd, driver_fd);
            if (merged >= 0) {
                close(export_fd);
                close(driver_fd);
                *pNativeFenceFd = merged;
                return VK_SUCCESS;
            }
            // If SYNC_IOC_MERGE is unsupported on one of the fds, drain export_fd cleanly first.
            struct pollfd pfd = { .fd = export_fd, .events = POLLIN };
            int prc;
            do {
                prc = poll(&pfd, 1, 3000);
            } while (prc < 0 && errno == EINTR);
            close(export_fd);
            *pNativeFenceFd = driver_fd;
            return VK_SUCCESS;
        }
        pthread_mutex_unlock(&s->wsi_mu);
    }

fallback_direct:
    pthread_mutex_lock(&s->queue_mu);
    VkResult rc = s->real_signal_release_android(
        queue, waitSemaphoreCount, pWaitSemaphores, image, pNativeFenceFd);
    pthread_mutex_unlock(&s->queue_mu);
    return rc;
}

static void mali_cmd_pipeline_barrier2_common(VkCommandBuffer cb,
                                              const VkDependencyInfo* pDependencyInfo,
                                              int is_khr) {
    MaliDeviceSlot* s = __atomic_load_n(&g_fast_device, __ATOMIC_ACQUIRE);
    if (!s) {
        pthread_mutex_lock(&g_mali_mu);
        for (int i = 0; i < MALI_MAX_DEVICES; ++i) {
            if (g_devices[i].device && g_devices[i].active) {
                s = &g_devices[i];
                break;
            }
        }
        pthread_mutex_unlock(&g_mali_mu);
    }

    PFN_vkCmdPipelineBarrier2 real_fn = NULL;
    if (s) {
        real_fn = is_khr
            ? (s->real_cmd_pipeline_barrier2_khr
                   ? (PFN_vkCmdPipelineBarrier2)s->real_cmd_pipeline_barrier2_khr
                   : s->real_cmd_pipeline_barrier2)
            : (s->real_cmd_pipeline_barrier2
                   ? s->real_cmd_pipeline_barrier2
                   : (PFN_vkCmdPipelineBarrier2)s->real_cmd_pipeline_barrier2_khr);
    }
    if (!real_fn) {
        real_fn = (PFN_vkCmdPipelineBarrier2)resolve_instance_fn(
            VK_NULL_HANDLE, is_khr ? "vkCmdPipelineBarrier2KHR" : "vkCmdPipelineBarrier2");
    }
    if (!real_fn || !pDependencyInfo) return;

    if (s && s->active) {
        VkMemoryBarrier2 stack_m[8];
        VkImageMemoryBarrier2 stack_i[16];
        VkMemoryBarrier2* m_buf = stack_m;
        VkImageMemoryBarrier2* i_buf = stack_i;
        uint32_t m_cap = 8U;
        uint32_t i_cap = 16U;
        if (pDependencyInfo->memoryBarrierCount > 8U) {
            m_buf = malloc(pDependencyInfo->memoryBarrierCount * sizeof(*m_buf));
            m_cap = m_buf ? pDependencyInfo->memoryBarrierCount : 0U;
        }
        if (pDependencyInfo->imageMemoryBarrierCount > 16U) {
            i_buf = malloc(pDependencyInfo->imageMemoryBarrierCount * sizeof(*i_buf));
            i_cap = i_buf ? pDependencyInfo->imageMemoryBarrierCount : 0U;
        }
        VkDependencyInfo mod;
        int narrowed = idroid_mali_narrow_barrier2(
            pDependencyInfo, &mod, m_buf, m_cap, i_buf, i_cap);
        real_fn(cb, narrowed ? &mod : pDependencyInfo);
        if (m_buf && m_buf != stack_m) free(m_buf);
        if (i_buf && i_buf != stack_i) free(i_buf);
        return;
    }

    real_fn(cb, pDependencyInfo);
}

static void VKAPI_CALL mali_vkCmdPipelineBarrier2(VkCommandBuffer cb,
                                                  const VkDependencyInfo* pDependencyInfo) {
    mali_cmd_pipeline_barrier2_common(cb, pDependencyInfo, 0);
}

static void VKAPI_CALL mali_vkCmdPipelineBarrier2KHR(VkCommandBuffer cb,
                                                     const VkDependencyInfo* pDependencyInfo) {
    mali_cmd_pipeline_barrier2_common(cb, pDependencyInfo, 1);
}

typedef struct {
    const char* name;
    PFN_vkVoidFunction fn;
} MaliHookEntry;

static const MaliHookEntry k_mali_device_hooks[] = {
    {"vkGetDeviceQueue", (PFN_vkVoidFunction)mali_vkGetDeviceQueue},
    {"vkGetDeviceQueue2", (PFN_vkVoidFunction)mali_vkGetDeviceQueue2},
    {"vkQueueSubmit", (PFN_vkVoidFunction)mali_vkQueueSubmit},
    {"vkQueueSubmit2", (PFN_vkVoidFunction)mali_vkQueueSubmit2},
    {"vkQueueSubmit2KHR", (PFN_vkVoidFunction)mali_vkQueueSubmit2KHR},
    {"vkQueueWaitIdle", (PFN_vkVoidFunction)mali_vkQueueWaitIdle},
    {"vkDeviceWaitIdle", (PFN_vkVoidFunction)mali_vkDeviceWaitIdle},
    {"vkQueueBindSparse", (PFN_vkVoidFunction)mali_vkQueueBindSparse},
    {"vkAcquireImageANDROID", (PFN_vkVoidFunction)mali_vkAcquireImageANDROID},
    {"vkQueueSignalReleaseImageANDROID", (PFN_vkVoidFunction)mali_vkQueueSignalReleaseImageANDROID},
    {"vkCmdPipelineBarrier2", (PFN_vkVoidFunction)mali_vkCmdPipelineBarrier2},
    {"vkCmdPipelineBarrier2KHR", (PFN_vkVoidFunction)mali_vkCmdPipelineBarrier2KHR},
};

static PFN_vkVoidFunction lookup_mali_device_hook(const char* name) {
    for (size_t i = 0; i < sizeof(k_mali_device_hooks) / sizeof(k_mali_device_hooks[0]); ++i) {
        if (strcmp(name, k_mali_device_hooks[i].name) == 0) return k_mali_device_hooks[i].fn;
    }
    return NULL;
}

static PFN_vkVoidFunction VKAPI_CALL mali_vkGetDeviceProcAddr(VkDevice device, const char* pName) {
    pthread_mutex_lock(&g_mali_mu);
    MaliDeviceSlot* s = find_device_slot_locked(device);
    pthread_mutex_unlock(&g_mali_mu);
    if (!s || !pName) {
        return g_backend_gdpa ? g_backend_gdpa(device, pName) : NULL;
    }
    PFN_vkGetDeviceProcAddr gdpa = s->next_gdpa ? s->next_gdpa : g_backend_gdpa;

    if (strcmp(pName, "vkGetDeviceProcAddr") == 0) {
        return (PFN_vkVoidFunction)mali_vkGetDeviceProcAddr;
    }
    if (strcmp(pName, "vkDestroyDevice") == 0) {
        return (PFN_vkVoidFunction)mali_vkDestroyDevice;
    }
    if (!s->active) {
        return gdpa ? gdpa(device, pName) : NULL;
    }

    PFN_vkVoidFunction hook = lookup_mali_device_hook(pName);
    if (hook) {
        if (strcmp(pName, "vkAcquireImageANDROID") == 0 && !s->real_acquire_image_android) {
            return gdpa ? gdpa(device, pName) : NULL;
        }
        if (strcmp(pName, "vkQueueSignalReleaseImageANDROID") == 0 &&
            !s->real_signal_release_android) {
            return gdpa ? gdpa(device, pName) : NULL;
        }
        if (strcmp(pName, "vkCmdPipelineBarrier2") == 0 && !s->real_cmd_pipeline_barrier2) {
            return gdpa ? gdpa(device, pName) : NULL;
        }
        if (strcmp(pName, "vkCmdPipelineBarrier2KHR") == 0 && !s->real_cmd_pipeline_barrier2_khr) {
            return gdpa ? gdpa(device, pName) : NULL;
        }
        return hook;
    }

    return gdpa ? gdpa(device, pName) : NULL;
}

static PFN_vkVoidFunction VKAPI_CALL mali_hal_GetInstanceProcAddr(VkInstance instance,
                                                                 const char* pName) {
    if (!pName) return NULL;
    if (strcmp(pName, "vkGetInstanceProcAddr") == 0) {
        return (PFN_vkVoidFunction)mali_hal_GetInstanceProcAddr;
    }
    if (strcmp(pName, "vkCreateInstance") == 0) return (PFN_vkVoidFunction)mali_vkCreateInstance;
    if (strcmp(pName, "vkDestroyInstance") == 0) return (PFN_vkVoidFunction)mali_vkDestroyInstance;
    if (strcmp(pName, "vkEnumeratePhysicalDevices") == 0) {
        return (PFN_vkVoidFunction)mali_vkEnumeratePhysicalDevices;
    }
    if (strcmp(pName, "vkGetPhysicalDeviceQueueFamilyProperties") == 0) {
        return (PFN_vkVoidFunction)mali_vkGetPhysicalDeviceQueueFamilyProperties;
    }
    if (strcmp(pName, "vkGetPhysicalDeviceQueueFamilyProperties2") == 0) {
        return (PFN_vkVoidFunction)mali_vkGetPhysicalDeviceQueueFamilyProperties2;
    }
    if (strcmp(pName, "vkGetPhysicalDeviceQueueFamilyProperties2KHR") == 0) {
        return (PFN_vkVoidFunction)mali_vkGetPhysicalDeviceQueueFamilyProperties2KHR;
    }
    if (strcmp(pName, "vkCreateDevice") == 0) return (PFN_vkVoidFunction)mali_vkCreateDevice;
    if (strcmp(pName, "vkGetDeviceProcAddr") == 0) {
        return (PFN_vkVoidFunction)mali_vkGetDeviceProcAddr;
    }
    if (strcmp(pName, "vkDestroyDevice") == 0) return (PFN_vkVoidFunction)mali_vkDestroyDevice;
    if (instance) {
        int has_g615 = 0;
        pthread_mutex_lock(&g_mali_mu);
        for (int i = 0; i < MALI_MAX_INSTANCES; ++i) {
            if (g_instances[i].instance == instance) {
                has_g615 = g_instances[i].has_g615;
                break;
            }
        }
        pthread_mutex_unlock(&g_mali_mu);
        if (has_g615) {
            PFN_vkVoidFunction hook = lookup_mali_device_hook(pName);
            if (hook) {
                PFN_vkGetInstanceProcAddr gipa = gipa_for_instance(instance);
                return (gipa && gipa(instance, pName)) ? hook : NULL;
            }
        }
    }

    PFN_vkGetInstanceProcAddr gipa = gipa_for_instance(instance);
    return gipa ? gipa(instance, pName) : NULL;
}

// ---- Android HAL ICD loader (used inside libadrenotools driverNs when loaded via HMI) ----

#if defined(__ANDROID__) && !defined(IDROID_MALI_NO_HAL_LOADER)
static int try_open_hal_handle(void* handle, const char* source_label) {
    if (!handle) return 0;
    mali_hwvulkan_module_t* hmi = (mali_hwvulkan_module_t*)dlsym(handle, "HMI");
    if (!hmi || hmi == &HMI || !hmi->common.methods || !hmi->common.methods->open) {
        dlclose(handle);
        return 0;
    }
    g_backend_dl = handle;
    g_backend_hmi = hmi;
    mali_log("wrapped system Vulkan HAL ICD %s", source_label);
    return 1;
}

static int try_open_hal_path(const char* path) {
    if (!path || !path[0]) return 0;
    char resolved[PATH_MAX];
    const char* target = path;
    if (path[0] == '/' && realpath(path, resolved) != NULL) target = resolved;
    void* h = dlopen(target, RTLD_NOW | RTLD_LOCAL);
    if (!h) return 0;
    return try_open_hal_handle(h, target);
}

static void init_system_hal_backend(void) {
    char hw_vk[PROP_VALUE_MAX] = {0};
    char board[PROP_VALUE_MAX] = {0};
    __system_property_get("ro.hardware.vulkan", hw_vk);
    __system_property_get("ro.board.platform", board);

    // Ask Android's libvndksupport first so sphal/vendor namespace resolution handles SoC layout.
    if (hw_vk[0]) {
        char soname[128];
        snprintf(soname, sizeof(soname), "vulkan.%s.so", hw_vk);
        void* vndk = dlopen("libvndksupport.so", RTLD_NOW | RTLD_LOCAL);
        if (vndk) {
            typedef void* (*LoadSphalFn)(const char*, int);
            LoadSphalFn load_sphal =
                (LoadSphalFn)dlsym(vndk, "android_load_sphal_library");
            if (load_sphal && try_open_hal_handle(load_sphal(soname, RTLD_NOW | RTLD_LOCAL), soname)) {
                return;
            }
            dlclose(vndk);
        }

        typedef struct android_namespace_t* (*GetExportedNsFn)(const char*);
        GetExportedNsFn get_ns = (GetExportedNsFn)dlsym(RTLD_DEFAULT, "android_get_exported_namespace");
        if (get_ns) {
            static const char* const ns_names[] = {"sphal", "vendor", "default", NULL};
            for (int i = 0; ns_names[i]; ++i) {
                struct android_namespace_t* ns = get_ns(ns_names[i]);
                if (!ns) continue;
                android_dlextinfo info = {
                    .flags = ANDROID_DLEXT_USE_NAMESPACE,
                    .library_namespace = ns,
                };
                void* h = android_dlopen_ext(soname, RTLD_NOW | RTLD_LOCAL, &info);
                if (try_open_hal_handle(h, soname)) return;
            }
        }
    }

    char path[PATH_MAX];
    if (try_open_hal_path("/vendor/lib64/egl/libGLES_mali.so")) return;
    if (board[0]) {
        snprintf(path, sizeof(path), "/vendor/lib64/egl/%s/libGLES_mali.so", board);
        if (try_open_hal_path(path)) return;
        if (hw_vk[0]) {
            snprintf(path, sizeof(path), "/vendor/lib64/hw/%s/vulkan.%s.so", board, hw_vk);
            if (try_open_hal_path(path)) return;
        }
    }
    if (hw_vk[0]) {
        snprintf(path, sizeof(path), "/vendor/lib64/hw/vulkan.%s.so", hw_vk);
        if (try_open_hal_path(path)) return;
    }
    try_open_hal_path("/vendor/lib64/hw/vulkan.mali.so");
}

static int mali_hwvulkan_close(struct mali_hw_device_t* device) {
    MaliWrappedHwDev* w = (MaliWrappedHwDev*)device;
    int rc = 0;
    if (w->real_dev && w->real_dev->common.close) {
        rc = w->real_dev->common.close(&w->real_dev->common);
    }
    free(w);
    return rc;
}

static VkResult VKAPI_CALL mali_hal_CreateInstance(const VkInstanceCreateInfo* pCreateInfo,
                                                   const VkAllocationCallbacks* pAllocator,
                                                   VkInstance* pInstance) {
    return mali_vkCreateInstance(pCreateInfo, pAllocator, pInstance);
}

static int mali_hwvulkan_open(const struct mali_hw_module_t* module,
                              const char* id,
                              struct mali_hw_device_t** device) {
    if (!id || strcmp(id, MALI_HWVULKAN_DEVICE_0) != 0 || !device) return -EINVAL;
    pthread_once(&g_backend_once, init_system_hal_backend);
    if (!g_backend_hmi) return -ENODEV;

    mali_hw_device_t* raw_dev = NULL;
    int rc = g_backend_hmi->common.methods->open(&g_backend_hmi->common, id, &raw_dev);
    if (rc != 0 || !raw_dev) return rc ? rc : -ENODEV;

    mali_hwvulkan_device_t* real_vk = (mali_hwvulkan_device_t*)raw_dev;
    pthread_mutex_lock(&g_mali_mu);
    if (!g_backend_gipa) g_backend_gipa = real_vk->GetInstanceProcAddr;
    pthread_mutex_unlock(&g_mali_mu);

    MaliWrappedHwDev* wrap = calloc(1, sizeof(*wrap));
    if (!wrap) {
        if (raw_dev->close) raw_dev->close(raw_dev);
        return -ENOMEM;
    }
    wrap->real_dev = real_vk;
    wrap->wrapped.common.tag = MALI_HW_DEVICE_TAG;
    wrap->wrapped.common.version = MALI_HWVULKAN_DEV_API_VERSION_0_1;
    wrap->wrapped.common.module = (struct mali_hw_module_t*)module;
    wrap->wrapped.common.close = mali_hwvulkan_close;
    wrap->wrapped.EnumerateInstanceExtensionProperties = real_vk->EnumerateInstanceExtensionProperties;
    wrap->wrapped.CreateInstance = mali_hal_CreateInstance;
    wrap->wrapped.GetInstanceProcAddr = mali_hal_GetInstanceProcAddr;
    *device = &wrap->wrapped.common;
    return 0;
}

static mali_hw_module_methods_t g_mali_hmi_methods = {
    .open = mali_hwvulkan_open,
};

__attribute__((visibility("default"))) mali_hwvulkan_module_t HMI = {
    .common = {
        .tag = MALI_HW_MODULE_TAG,
        .module_api_version = 0x0100,
        .hal_api_version = 0x0100,
        .id = MALI_HWVULKAN_MODULE_ID,
        .name = "iDroid Mali Vulkan HAL Wrapper",
        .author = "iDroid",
        .methods = &g_mali_hmi_methods,
        .dso = NULL,
        .reserved = {0},
    },
};
#endif
