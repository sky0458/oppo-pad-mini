/* SPDX-License-Identifier: MIT */
#ifndef EVNC_VULKAN_PROBE_H
#define EVNC_VULKAN_PROBE_H

#include <stdint.h>

enum evnc_vk_status {
    EVNC_VK_OK = 0,
    EVNC_VK_INVALID_ARGUMENT,
    EVNC_VK_NO_LOADER,
    EVNC_VK_MISSING_ENTRY,
    EVNC_VK_API_UNSUPPORTED,
    EVNC_VK_EXTENSION_UNSUPPORTED,
    EVNC_VK_ENUMERATION_FAILED,
    EVNC_VK_NO_DEVICE,
    EVNC_VK_DRIVER_FAILURE,
    EVNC_VK_MEMORY_TYPE_UNSUPPORTED,
    EVNC_VK_BUDGET_REJECTED,
    EVNC_VK_PIXEL_MISMATCH,
    EVNC_VK_INJECTED_FAILURE,
    EVNC_VK_SURFACE_UNSUPPORTED,
    EVNC_VK_SURFACE_CHANGED,
    EVNC_VK_ARENA_OCCUPIED
};

/* Cold-path capability snapshot, not a renderer or a memory reservation.
 * No Vulkan handles, pointers or driver-owned strings escape this call.
 * Requirements refer to unbound resources, not allocated GPU memory.
 * Fields other than vk_result and status are valid only on success. */
struct evnc_vk_report {
    uint32_t loader_version;
    uint32_t device_version;
    uint32_t vendor_id;
    uint32_t device_id;
    uint32_t driver_version;
    uint32_t queue_family;
    uint32_t timestamp_valid_bits;
    uint32_t format;
    uint32_t max_image_dimension;
    uint32_t memory_budget_available;
    uint32_t swapchain_available;
    uint32_t image_memory_type;
    uint32_t staging_memory_type;
    uint32_t image_dedicated_required;
    uint32_t image_dedicated_preferred;
    uint32_t staging_dedicated_required;
    uint32_t staging_dedicated_preferred;
    uint32_t staging_host_coherent;
    uint64_t image_bytes;
    uint64_t image_alignment;
    uint64_t staging_bytes;
    uint64_t staging_alignment;
    uint64_t non_coherent_atom_size;
    uint64_t image_heap_bytes;
    uint64_t staging_heap_bytes;
    int32_t vk_result;
    uint32_t image_heap_index;
    uint32_t staging_heap_index;
};

enum evnc_vk_status evnc_vk_probe(uint32_t width, uint32_t height,
        uint64_t staging_bytes, struct evnc_vk_report *report);

#endif
