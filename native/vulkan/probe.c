/* SPDX-License-Identifier: MIT
 * A1a: platform loader and cold-path capability/resource requirement probe.
 * Use Khronos/NDK ABI declarations; no hand-written Vulkan struct layouts.
 * No Java, Surface, pixel allocation, queue submission or decoder integration.
 */
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>
#include <dlfcn.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>

#include "probe_internal.h"
#include "staging_policy.h"

#define MAX_DEVICES 32u
#define MAX_QUEUES 128u
#define MAX_EXTENSIONS 512u

#define MAX_PIXELS 16777216ull

/* The loader path is fixed in production, never supplied by the network or UI. */
#if defined(EVNC_TEST_MISSING_LOADER) && !defined(__ANDROID__)
#define LOADER_NAME "/__evnc_nonexistent_vulkan_loader__/libvulkan.so"
#elif defined(__ANDROID__)
#define LOADER_NAME "libvulkan.so"
#else
#define LOADER_NAME "libvulkan.so.1"
#endif

struct device_choice {
    VkPhysicalDevice physical;
    VkPhysicalDeviceProperties properties;
    VkPhysicalDeviceMemoryProperties memory;
    uint32_t family;
    uint32_t timestamp_bits;
    VkFormat format;
    bool memory_budget;
    bool swapchain;
    bool independent_queue;
};

static bool has_extension(const VkExtensionProperties *extensions, uint32_t count,
                          const char *name) {
    for (uint32_t i = 0; i < count; ++i) {
        if (strcmp(extensions[i].extensionName, name) == 0) return true;
    }
    return false;
}

static bool choose_memory(const VkPhysicalDeviceMemoryProperties *memory,
        const VkMemoryRequirements *requirements, VkMemoryPropertyFlags required,
        VkMemoryPropertyFlags preferred, uint32_t *index, uint64_t *heap_size) {
    bool found = false;
    bool found_preferred = false;
    for (uint32_t i = 0; i < memory->memoryTypeCount && i < VK_MAX_MEMORY_TYPES; ++i) {
        if (!(requirements->memoryTypeBits & (1u << i))) continue;
        const VkMemoryType type = memory->memoryTypes[i];
        if ((type.propertyFlags & required) != required
                || type.heapIndex >= memory->memoryHeapCount
                || memory->memoryHeaps[type.heapIndex].size < requirements->size) continue;
        const bool good = (type.propertyFlags & preferred) == preferred;
        if (!found || (!found_preferred && good)) {
            *index = i;
            *heap_size = memory->memoryHeaps[type.heapIndex].size;
            found = true;
            found_preferred = good;
        }
    }
    return found;
}

/* Prefer coherent+cached staging on unified-memory SoCs so sequential tile
 * copies hit CPU cache without adding non-coherent flush overhead; fall back
 * to plain coherent, then any host-visible memory (flushed by atom size). */
static bool choose_staging_memory(const VkPhysicalDeviceMemoryProperties *memory,
        const VkMemoryRequirements *requirements, uint32_t *index, uint64_t *heap_size) {
    const VkMemoryPropertyFlags cached_coherent =
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
        | VK_MEMORY_PROPERTY_HOST_CACHED_BIT;
    if (choose_memory(memory, requirements, cached_coherent, cached_coherent, index, heap_size)) {
        return true;
    }
    return choose_memory(memory, requirements, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT,
            VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, index, heap_size);
}

#define INSTANCE_FN(type, name) \
    PFN_##type name = (PFN_##type)get_instance(instance, #type); \
    if (!name) { status = EVNC_VK_MISSING_ENTRY; goto cleanup; }
#define DEVICE_FN(type, name) \
    PFN_##type name = (PFN_##type)get_device(device, #type); \
    if (!name) { status = EVNC_VK_MISSING_ENTRY; goto cleanup; }

static enum evnc_vk_status run(uint32_t width, uint32_t height,
        uint64_t staging_bytes, struct evnc_vk_report *report,
        evnc_vk_resource_action action, void *context,
        const struct evnc_vk_surface_request *wsi, struct evnc_vk_platform *owned, bool with_texture, bool compute) {
    // A detached mapped arena has no persistent sampled image or upload buffer.
    // Framebuffer format and present-capable family are checked on actual attach.
    bool detached = owned && !with_texture && (!wsi || !wsi->create);
    if (!report) return EVNC_VK_INVALID_ARGUMENT;
    memset(report, 0, sizeof(*report));
    if (!width || !height || (uint64_t)width * height > MAX_PIXELS
            || (!detached && !evnc_staging_allowed(width, height, compute, staging_bytes))) {
        return EVNC_VK_INVALID_ARGUMENT;
    }
    enum evnc_vk_status status = EVNC_VK_MISSING_ENTRY;
    VkResult result = VK_SUCCESS;
    VkInstance instance = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkSurfaceKHR surface = VK_NULL_HANDLE;
    PFN_vkDestroySurfaceKHR destroy_surface = NULL;
    PFN_vkGetPhysicalDeviceSurfaceSupportKHR surface_support = NULL;
    const char *maintenance_device = NULL;
    VkImage image = VK_NULL_HANDLE;
    VkBuffer staging = VK_NULL_HANDLE;
    VkExtensionProperties *extensions = NULL;
    PFN_vkDestroyImage destroy_image = NULL;
    PFN_vkDestroyBuffer destroy_buffer = NULL;
    void *loader = dlopen(LOADER_NAME, RTLD_NOW | RTLD_LOCAL);
    if (!loader) return EVNC_VK_NO_LOADER;

    PFN_vkGetInstanceProcAddr get_instance =
        (PFN_vkGetInstanceProcAddr)dlsym(loader, "vkGetInstanceProcAddr");
    /* Core destruction trampolines are resolved before creating any handles. */
    PFN_vkDestroyInstance destroy_instance =
        (PFN_vkDestroyInstance)dlsym(loader, "vkDestroyInstance");
    PFN_vkDestroyDevice destroy_device =
        (PFN_vkDestroyDevice)dlsym(loader, "vkDestroyDevice");
    if (!get_instance || !destroy_instance || !destroy_device) goto cleanup;

    PFN_vkEnumerateInstanceVersion enumerate_version =
        (PFN_vkEnumerateInstanceVersion)get_instance(VK_NULL_HANDLE, "vkEnumerateInstanceVersion");
    if (!enumerate_version) { status = EVNC_VK_API_UNSUPPORTED; goto cleanup; }
    result = enumerate_version(&report->loader_version);
    if (result != VK_SUCCESS) { status = EVNC_VK_DRIVER_FAILURE; goto cleanup; }
    if (report->loader_version < VK_API_VERSION_1_1) {
        status = EVNC_VK_API_UNSUPPORTED; goto cleanup;
    }
    const char *instance_extensions[4] = {VK_KHR_SURFACE_EXTENSION_NAME, "VK_KHR_android_surface"};
    uint32_t instance_extension_count = 0;
    bool need_surface = wsi != NULL;
#ifdef __ANDROID__
    need_surface = true;
#endif
    if (wsi) instance_extensions[1] = wsi->extension;
    if (need_surface) {
    INSTANCE_FN(vkEnumerateInstanceExtensionProperties, enumerate_instance_extensions);
    uint32_t count = 0;
    result = enumerate_instance_extensions(NULL, &count, NULL);
    if (result != VK_SUCCESS || !count || count > MAX_EXTENSIONS) {
        status = EVNC_VK_ENUMERATION_FAILED; goto cleanup;
    }
    extensions = calloc(count, sizeof(*extensions));
    if (!extensions) { status = EVNC_VK_DRIVER_FAILURE; goto cleanup; }
    result = enumerate_instance_extensions(NULL, &count, extensions);
    if (result != VK_SUCCESS) { status = EVNC_VK_ENUMERATION_FAILED; goto cleanup; }
    if (!has_extension(extensions, count, instance_extensions[0])
            || !has_extension(extensions, count, instance_extensions[1])) {
        status = EVNC_VK_EXTENSION_UNSUPPORTED; goto cleanup;
    }
    instance_extension_count = 2;
    if (wsi) {
        /* Explicit WSI completion is mandatory in this diagnostic.
         * KHR/EXT feature and fence structures are ABI aliases. */
        const char *caps2 = "VK_KHR_get_surface_capabilities2";
        if (!has_extension(extensions, count, caps2)) {
            status = EVNC_VK_EXTENSION_UNSUPPORTED; goto cleanup;
        }
        instance_extensions[2] = caps2;
        if (has_extension(extensions, count, "VK_KHR_surface_maintenance1")) {
            instance_extensions[3] = "VK_KHR_surface_maintenance1";
            maintenance_device = "VK_KHR_swapchain_maintenance1";
        } else if (has_extension(extensions, count, "VK_EXT_surface_maintenance1")) {
            instance_extensions[3] = "VK_EXT_surface_maintenance1";
            maintenance_device = "VK_EXT_swapchain_maintenance1";
        } else {
            status = EVNC_VK_EXTENSION_UNSUPPORTED; goto cleanup;
        }
        instance_extension_count = 4;
    }
    free(extensions); extensions = NULL;
    }
    INSTANCE_FN(vkCreateInstance, create_instance);
    const VkApplicationInfo app = {
        .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
        .pApplicationName = "External VNC capability probe",
        .apiVersion = VK_API_VERSION_1_1
    };
    const VkInstanceCreateInfo instance_info = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .pApplicationInfo = &app,
        .enabledExtensionCount = instance_extension_count,
        .ppEnabledExtensionNames = instance_extension_count ? instance_extensions : NULL
    };
    result = create_instance(&instance_info, NULL, &instance);
    if (result != VK_SUCCESS) { status = EVNC_VK_DRIVER_FAILURE; goto cleanup; }

    if (wsi) {
        destroy_surface = (PFN_vkDestroySurfaceKHR)get_instance(instance, "vkDestroySurfaceKHR");
        surface_support = (PFN_vkGetPhysicalDeviceSurfaceSupportKHR)get_instance(instance, "vkGetPhysicalDeviceSurfaceSupportKHR");
        if (!destroy_surface || !surface_support) goto cleanup;
        if (wsi->create) result = wsi->create(instance, get_instance, wsi->platform, &surface);
        if (result != VK_SUCCESS) { status = EVNC_VK_DRIVER_FAILURE; goto cleanup; }
    }
    INSTANCE_FN(vkEnumeratePhysicalDevices, enumerate_devices);
    INSTANCE_FN(vkGetPhysicalDeviceProperties, get_properties);
    INSTANCE_FN(vkGetPhysicalDeviceFeatures2, get_features);
    INSTANCE_FN(vkGetPhysicalDeviceMemoryProperties, get_memory);
    INSTANCE_FN(vkGetPhysicalDeviceQueueFamilyProperties, get_queues);
    INSTANCE_FN(vkGetPhysicalDeviceFormatProperties, get_format);
    INSTANCE_FN(vkGetPhysicalDeviceImageFormatProperties, get_image_format);
    INSTANCE_FN(vkEnumerateDeviceExtensionProperties, enumerate_extensions);
    INSTANCE_FN(vkCreateDevice, create_device);
    INSTANCE_FN(vkGetDeviceProcAddr, get_device);

    VkPhysicalDevice physicals[MAX_DEVICES];
    uint32_t device_count = MAX_DEVICES;
    result = enumerate_devices(instance, &device_count, physicals);
    if (result != VK_SUCCESS) { status = EVNC_VK_ENUMERATION_FAILED; goto cleanup; }
    struct device_choice choice = {0};
    const VkImageUsageFlags usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
            | (action ? VK_IMAGE_USAGE_TRANSFER_SRC_BIT : 0)
            | (compute ? VK_IMAGE_USAGE_STORAGE_BIT : 0);
    for (uint32_t i = 0; i < device_count; ++i) {
        struct device_choice candidate = {.physical = physicals[i]};
        get_properties(candidate.physical, &candidate.properties);
        if (candidate.properties.apiVersion < VK_API_VERSION_1_1
                || (!detached && (width > candidate.properties.limits.maxImageDimension2D
                    || height > candidate.properties.limits.maxImageDimension2D))
                || (compute && staging_bytes > candidate.properties.limits.maxStorageBufferRange)) continue;

        uint32_t queue_count = 0;
        get_queues(candidate.physical, &queue_count, NULL);
        if (!queue_count || queue_count > MAX_QUEUES) continue;
        VkQueueFamilyProperties queues[MAX_QUEUES];
        get_queues(candidate.physical, &queue_count, queues);
        bool graphics = false;
        for (uint32_t q = 0; q < queue_count; ++q) {
            const VkQueueFlags required_queue = VK_QUEUE_GRAPHICS_BIT | (compute ? VK_QUEUE_COMPUTE_BIT : 0);
            if (queues[q].queueCount && (queues[q].queueFlags & required_queue) == required_queue) {
                if (surface) {
                    VkBool32 supported = VK_FALSE;
                    result = surface_support(candidate.physical, q, surface, &supported);
                    if (result != VK_SUCCESS) { status = EVNC_VK_DRIVER_FAILURE; goto cleanup; }
                    if (!supported) continue;
                }
                candidate.family = q;
                candidate.independent_queue = owned && !with_texture && (!wsi || !wsi->create)
                    && queues[q].queueCount > 1 && (queues[q].queueFlags & VK_QUEUE_COMPUTE_BIT);
                candidate.timestamp_bits = queues[q].timestampValidBits;
                graphics = true;
                break;
            }
        }
        if (!graphics) continue;

        const VkFormat formats[] = {VK_FORMAT_B8G8R8A8_UNORM, VK_FORMAT_R8G8B8A8_UNORM};
        for (size_t f = 0; !detached && f < sizeof(formats) / sizeof(formats[0]); ++f) {
            /* Typed rgba8 storage image; do not assume BGRA storage support. */
            if (compute && formats[f] != VK_FORMAT_R8G8B8A8_UNORM) continue;
            VkFormatProperties format_properties;
            get_format(candidate.physical, formats[f], &format_properties);
            const VkFormatFeatureFlags required =
                VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_TRANSFER_DST_BIT
                    | (action ? VK_FORMAT_FEATURE_TRANSFER_SRC_BIT : 0)
                    | (compute ? VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT : 0);
            if ((format_properties.optimalTilingFeatures & required) != required) continue;
            VkImageFormatProperties image_properties;
            VkResult supported = get_image_format(candidate.physical, formats[f],
                VK_IMAGE_TYPE_2D, VK_IMAGE_TILING_OPTIMAL, usage, 0, &image_properties);
            if (supported == VK_SUCCESS && width <= image_properties.maxExtent.width
                    && height <= image_properties.maxExtent.height
                    && (image_properties.sampleCounts & VK_SAMPLE_COUNT_1_BIT)) {
                candidate.format = formats[f];
                break;
            }
        }
        if (!detached && candidate.format == VK_FORMAT_UNDEFINED) continue;

        bool maintenance_supported = false;
        uint32_t extension_count = 0;
        result = enumerate_extensions(candidate.physical, NULL, &extension_count, NULL);
        if (result != VK_SUCCESS || extension_count > MAX_EXTENSIONS) {
            status = EVNC_VK_ENUMERATION_FAILED; goto cleanup;
        }
        if (extension_count) {
            extensions = calloc(extension_count, sizeof(*extensions));
            if (!extensions) { status = EVNC_VK_DRIVER_FAILURE; goto cleanup; }
            result = enumerate_extensions(candidate.physical, NULL, &extension_count, extensions);
            if (result != VK_SUCCESS) { status = EVNC_VK_ENUMERATION_FAILED; goto cleanup; }
            candidate.swapchain = has_extension(extensions, extension_count, VK_KHR_SWAPCHAIN_EXTENSION_NAME);
            candidate.memory_budget = has_extension(extensions, extension_count, VK_EXT_MEMORY_BUDGET_EXTENSION_NAME);
            maintenance_supported = maintenance_device && has_extension(extensions, extension_count, maintenance_device);
            free(extensions); extensions = NULL;
        }
        if (need_surface && !candidate.swapchain) continue;
        if (wsi) {
            if (!maintenance_supported) continue;
            VkPhysicalDeviceSwapchainMaintenance1FeaturesEXT maintenance = {
                .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SWAPCHAIN_MAINTENANCE_1_FEATURES_EXT
            };
            VkPhysicalDeviceFeatures2 features = {
                .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &maintenance
            };
            get_features(candidate.physical, &features);
            if (!maintenance.swapchainMaintenance1) continue;
        }
        get_memory(candidate.physical, &candidate.memory);
        choice = candidate;
        break;
    }
    if (choice.physical == VK_NULL_HANDLE) { status = EVNC_VK_NO_DEVICE; goto cleanup; }
    const float priority[] = {1.0f, 0.75f};
    const VkDeviceQueueCreateInfo queue_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = choice.family,
        .queueCount = choice.independent_queue ? 2 : 1,
        .pQueuePriorities = priority
    };
    const char *device_extensions[] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME, maintenance_device};
    const uint32_t device_extension_count = wsi ? 2 : need_surface ? 1 : 0;
    VkPhysicalDeviceSwapchainMaintenance1FeaturesEXT enabled_maintenance = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SWAPCHAIN_MAINTENANCE_1_FEATURES_EXT,
        .swapchainMaintenance1 = VK_TRUE
    };
    const VkDeviceCreateInfo device_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .pNext = wsi ? &enabled_maintenance : NULL,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &queue_info,
        .enabledExtensionCount = device_extension_count,
        .ppEnabledExtensionNames = device_extension_count ? device_extensions : NULL
    };
    result = create_device(choice.physical, &device_info, NULL, &device);
    if (result != VK_SUCCESS) { status = EVNC_VK_DRIVER_FAILURE; goto cleanup; }
    DEVICE_FN(vkGetDeviceQueue, get_queue);
    VkQueue queue = VK_NULL_HANDLE;
    get_queue(device, choice.family, 0, &queue);
    if (queue == VK_NULL_HANDLE) { status = EVNC_VK_DRIVER_FAILURE; goto cleanup; }
    VkQueue decode_queue = VK_NULL_HANDLE;
    if (choice.independent_queue) get_queue(device, choice.family, 1, &decode_queue);
    const struct evnc_vk_surface_context surface_context = {
            .instance = instance, .physical = choice.physical, .device = device,
            .queue = queue, .family = choice.family, .surface = surface,
            .get_instance = get_instance, .get_device = get_device,
            .width = width, .height = height, .timestamp_bits = choice.timestamp_bits,
            .timestamp_period = choice.properties.limits.timestampPeriod,
            .decode_queue = decode_queue, .vendor_id = choice.properties.vendorID,
            .device_id = choice.properties.deviceID, .driver_version = choice.properties.driverVersion
    };
    if (owned && !with_texture) {
        *owned = (struct evnc_vk_platform){
            .surface = surface_context, .loader = loader,
            .destroy_device = destroy_device, .destroy_surface = destroy_surface,
            .destroy_instance = destroy_instance
        };
        free(extensions);
        return EVNC_VK_OK;
    }
    if (wsi && !action && !with_texture) {
        status = wsi->action(&surface_context, wsi->context, &result);
        goto cleanup;
    }
    DEVICE_FN(vkCreateImage, create_image);
    DEVICE_FN(vkCreateBuffer, create_buffer);
    DEVICE_FN(vkGetImageMemoryRequirements2, get_image_requirements);
    DEVICE_FN(vkGetBufferMemoryRequirements2, get_buffer_requirements);
    destroy_image = (PFN_vkDestroyImage)get_device(device, "vkDestroyImage");
    destroy_buffer = (PFN_vkDestroyBuffer)get_device(device, "vkDestroyBuffer");
    if (!destroy_image || !destroy_buffer) goto cleanup;

    /* Unbound objects reveal the actual tiling/alignment and dedicated memory
     * requirements. No VkDeviceMemory is allocated by this probe. */
    const VkImageCreateInfo image_info = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D,
        .format = choice.format,
        .extent = {width, height, 1},
        .mipLevels = 1,
        .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = usage,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED
    };
    result = create_image(device, &image_info, NULL, &image);
    if (result != VK_SUCCESS) { status = EVNC_VK_DRIVER_FAILURE; goto cleanup; }
    VkBufferUsageFlags staging_usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | (action ? VK_BUFFER_USAGE_TRANSFER_DST_BIT : 0)
            | (compute ? VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT : 0);
#ifdef EVNC_LIVE_TEST
    if (with_texture) staging_usage |= VK_BUFFER_USAGE_TRANSFER_DST_BIT;
#endif
    const VkBufferCreateInfo staging_info = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = staging_bytes,
        .usage = staging_usage,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE
    };
    result = create_buffer(device, &staging_info, NULL, &staging);
    if (result != VK_SUCCESS) { status = EVNC_VK_DRIVER_FAILURE; goto cleanup; }

    VkMemoryDedicatedRequirements image_dedicated = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS
    };
    VkMemoryDedicatedRequirements staging_dedicated = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS
    };
    VkMemoryRequirements2 image_req = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2, .pNext = &image_dedicated
    };
    VkMemoryRequirements2 staging_req = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2, .pNext = &staging_dedicated
    };
    const VkImageMemoryRequirementsInfo2 image_query = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_REQUIREMENTS_INFO_2, .image = image
    };
    const VkBufferMemoryRequirementsInfo2 staging_query = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_REQUIREMENTS_INFO_2, .buffer = staging
    };
    get_image_requirements(device, &image_query, &image_req);
    get_buffer_requirements(device, &staging_query, &staging_req);
    if (!image_req.memoryRequirements.size || !image_req.memoryRequirements.alignment
            || staging_req.memoryRequirements.size < staging_bytes
            || !staging_req.memoryRequirements.alignment) {
        status = EVNC_VK_DRIVER_FAILURE; goto cleanup;
    }
    if (!choose_memory(&choice.memory, &image_req.memoryRequirements,
                VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                &report->image_memory_type, &report->image_heap_bytes)
            || !choose_staging_memory(&choice.memory, &staging_req.memoryRequirements,
                &report->staging_memory_type, &report->staging_heap_bytes)) {
        status = EVNC_VK_MEMORY_TYPE_UNSUPPORTED; goto cleanup;
    }
    report->device_version = choice.properties.apiVersion;
    report->vendor_id = choice.properties.vendorID;
    report->device_id = choice.properties.deviceID;
    report->driver_version = choice.properties.driverVersion;
    report->queue_family = choice.family;
    report->timestamp_valid_bits = choice.timestamp_bits;
    report->format = (uint32_t)choice.format;
    report->max_image_dimension = choice.properties.limits.maxImageDimension2D;
    report->memory_budget_available = choice.memory_budget;
    report->swapchain_available = choice.swapchain;
    report->image_bytes = image_req.memoryRequirements.size;
    report->image_alignment = image_req.memoryRequirements.alignment;
    report->staging_bytes = staging_req.memoryRequirements.size;
    report->staging_alignment = staging_req.memoryRequirements.alignment;
    report->image_dedicated_required = image_dedicated.requiresDedicatedAllocation;
    report->image_dedicated_preferred = image_dedicated.prefersDedicatedAllocation;
    report->staging_dedicated_required = staging_dedicated.requiresDedicatedAllocation;
    report->staging_dedicated_preferred = staging_dedicated.prefersDedicatedAllocation;
    report->staging_host_coherent = (choice.memory.memoryTypes[report->staging_memory_type].propertyFlags
                                    & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0;
    report->non_coherent_atom_size = choice.properties.limits.nonCoherentAtomSize;
    report->image_heap_index = choice.memory.memoryTypes[report->image_memory_type].heapIndex;
    report->staging_heap_index = choice.memory.memoryTypes[report->staging_memory_type].heapIndex;
    status = EVNC_VK_OK;
    if (owned && with_texture) {
        *owned = (struct evnc_vk_platform){
            .surface = surface_context, .loader = loader,
            .destroy_device = destroy_device, .destroy_surface = destroy_surface,
            .destroy_instance = destroy_instance,
            .image = image, .staging = staging,
            .destroy_image = destroy_image, .destroy_buffer = destroy_buffer,
            .requirements = *report
        };
        free(extensions);
        return EVNC_VK_OK;
    }
    if (action) {
        /* Callback owns any memory it binds, and must destroy the bound
         * objects before freeing memory. Clear transferred handles so the
         * common cleanup does not destroy them again. No pending work may
         * survive a normal callback return. */
        struct evnc_vk_resources resources = {
            .device = device, .queue = queue, .get_device = get_device,
            .image = &image, .staging = &staging,
            .width = width, .height = height, .staging_capacity = staging_bytes,
            .report = report, .surface = wsi ? &surface_context : NULL
        };
        status = action(&resources, context, &result);
    }

cleanup:
    /* No queue work was submitted: destruction needs no GPU wait. */
    free(extensions);
    if (staging != VK_NULL_HANDLE) destroy_buffer(device, staging, NULL);
    if (image != VK_NULL_HANDLE) destroy_image(device, image, NULL);
    if (device != VK_NULL_HANDLE) destroy_device(device, NULL);
    if (surface != VK_NULL_HANDLE) destroy_surface(instance, surface, NULL);
    if (instance != VK_NULL_HANDLE) destroy_instance(instance, NULL);
    dlclose(loader);
    if (status != EVNC_VK_OK) memset(report, 0, sizeof(*report));
    report->vk_result = (int32_t)result;
    return status;
}

enum evnc_vk_status evnc_vk_with_resources(uint32_t width, uint32_t height,
        uint64_t staging_bytes, struct evnc_vk_report *report,
        evnc_vk_resource_action action, void *context) {
    return run(width, height, staging_bytes, report, action, context, NULL, NULL, false, false);
}

/* Separate experimental resource recipe. Production transfer admission is unchanged. */
enum evnc_vk_status evnc_vk_with_compute_resources(uint32_t width, uint32_t height,
        uint64_t staging_bytes, struct evnc_vk_report *report,
        evnc_vk_resource_action action, void *context) {
    if (!action || !context) return EVNC_VK_INVALID_ARGUMENT;
    return run(width, height, staging_bytes, report, action, context, NULL, NULL, false, true);
}

enum evnc_vk_status evnc_vk_probe(uint32_t width, uint32_t height,
        uint64_t staging_bytes, struct evnc_vk_report *report) {
    return evnc_vk_with_resources(width, height, staging_bytes, report, NULL, NULL);
}

enum evnc_vk_status evnc_vk_with_surface(uint32_t width, uint32_t height,
        const struct evnc_vk_surface_request *request, int32_t *vk_result) {
    if (!vk_result) return EVNC_VK_INVALID_ARGUMENT;
    *vk_result = VK_SUCCESS;
    if (!request || !request->extension || !request->create || !request->action
            || !request->platform || !request->context) return EVNC_VK_INVALID_ARGUMENT;
    struct evnc_vk_report report;
    enum evnc_vk_status status = run(width, height, 1, &report, NULL, NULL, request, NULL, false, false);
    *vk_result = report.vk_result;
    return status;
}

/* Diagnostic combined texture+WSI path. The resources callback must finish
 * every GPU/WSI use before returning, just as the separate diagnostics do. */
enum evnc_vk_status evnc_vk_with_surface_resources(uint32_t width, uint32_t height,
        uint64_t staging_bytes, const struct evnc_vk_surface_request *request,
        evnc_vk_resource_action action, void *context, int32_t *vk_result) {
    if (!vk_result) return EVNC_VK_INVALID_ARGUMENT;
    *vk_result = VK_SUCCESS;
    if (!request || !request->extension || !request->create || !request->platform
            || !action || !context) return EVNC_VK_INVALID_ARGUMENT;
    struct evnc_vk_report report;
    enum evnc_vk_status status = run(width, height, staging_bytes, &report, action, context, request, NULL, false, false);
    *vk_result = report.vk_result;
    return status;
}

enum evnc_vk_status evnc_vk_platform_open(uint32_t width, uint32_t height,
        const struct evnc_vk_surface_request *request, struct evnc_vk_platform *owned,
        int32_t *vk_result) {
    if (!vk_result) return EVNC_VK_INVALID_ARGUMENT;
    *vk_result = VK_SUCCESS;
    if (!request || !request->extension || !request->create || !request->platform || !owned)
        return EVNC_VK_INVALID_ARGUMENT;
    memset(owned, 0, sizeof(*owned));
    struct evnc_vk_report report;
    enum evnc_vk_status status = run(width, height, 1, &report, NULL, NULL, request, owned, false, false);
    *vk_result = report.vk_result;
    return status;
}
/* Caller must establish all submission and WSI retirement proofs first. */
void evnc_vk_platform_close(struct evnc_vk_platform *owned) {
    if (!owned || !owned->loader) return;
    if (owned->staging) owned->destroy_buffer(owned->surface.device, owned->staging, NULL);
    if (owned->image) owned->destroy_image(owned->surface.device, owned->image, NULL);
    owned->destroy_device(owned->surface.device, NULL);
    if (owned->surface.surface) owned->destroy_surface(owned->surface.instance, owned->surface.surface, NULL);
    owned->destroy_instance(owned->surface.instance, NULL);
    dlclose(owned->loader);
    memset(owned, 0, sizeof(*owned));
}

enum evnc_vk_status evnc_vk_platform_open_texture(uint32_t width, uint32_t height,
        uint64_t staging_bytes, const struct evnc_vk_surface_request *request,
        struct evnc_vk_platform *owned, int32_t *vk_result) {
    if (!vk_result) return EVNC_VK_INVALID_ARGUMENT;
    *vk_result = VK_SUCCESS;
    if (!request || !request->extension || !request->create || !request->platform || !owned
            || staging_bytes < (uint64_t)width * 4) return EVNC_VK_INVALID_ARGUMENT;
    memset(owned, 0, sizeof(*owned));
    struct evnc_vk_report report;
    enum evnc_vk_status status = run(width, height, staging_bytes, &report,
        NULL, NULL, request, owned, true, false);
    *vk_result = report.vk_result;
    return status;
}

enum evnc_vk_status evnc_vk_platform_open_compute_texture(uint32_t width, uint32_t height,
        uint64_t staging_bytes, const struct evnc_vk_surface_request *request,
        struct evnc_vk_platform *owned, int32_t *vk_result) {
    if (!vk_result) return EVNC_VK_INVALID_ARGUMENT;
    *vk_result = VK_SUCCESS;
    if (!request || !request->extension || !request->create || !request->platform || !owned
            || staging_bytes < (uint64_t)width * 4) return EVNC_VK_INVALID_ARGUMENT;
    memset(owned, 0, sizeof(*owned));
    struct evnc_vk_report report;
    enum evnc_vk_status status = run(width, height, staging_bytes, &report,
        NULL, NULL, request, owned, true, true);
    *vk_result = report.vk_result;
    return status;
}


/* Device lifetime is not a swapchain lifetime. Select graphics now and
 * re-check physical-device + family against EACH actual Surface at attach.
 * NULL extension is solely for offscreen qualification, not live WSI. */
enum evnc_vk_status evnc_vk_platform_open_detached(uint32_t width, uint32_t height,
        const char *extension, struct evnc_vk_platform *owned, int32_t *result) {
    if (!owned || !result || !width || !height) return EVNC_VK_INVALID_ARGUMENT;
    struct evnc_vk_report report = {0};
    const struct evnc_vk_surface_request request = {.extension = extension};
    enum evnc_vk_status status = run(width, height, 1, &report, NULL, NULL,
        extension ? &request : NULL, owned, false, false);
    *result = report.vk_result;
    return status;
}
