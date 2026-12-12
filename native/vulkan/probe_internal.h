/* SPDX-License-Identifier: MIT */
#ifndef EVNC_VULKAN_PROBE_INTERNAL_H
#define EVNC_VULKAN_PROBE_INTERNAL_H
#ifndef VK_NO_PROTOTYPES
#define VK_NO_PROTOTYPES
#endif
#include <vulkan/vulkan.h>
#include "probe.h"

/* Internal cold-path handoff. No handles escape the owning call.
 * A callback that binds memory must destroy its bound objects and clear
 * their handles before freeing memory; it must drain submitted work before
 * returning. This is not a public renderer interface. */
struct evnc_vk_resources {
    VkDevice device;
    VkQueue queue;
    PFN_vkGetDeviceProcAddr get_device;
    VkImage *image;
    VkBuffer *staging;
    uint32_t width;
    uint32_t height;
    uint64_t staging_capacity;
    const struct evnc_vk_report *report;
};

typedef enum evnc_vk_status (*evnc_vk_resource_action)(
        struct evnc_vk_resources *, void *, VkResult *);

enum evnc_vk_status evnc_vk_with_resources(uint32_t width, uint32_t height,
        uint64_t staging_bytes, struct evnc_vk_report *report,
        evnc_vk_resource_action action, void *context);
#endif
