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
struct evnc_vk_surface_context;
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
    const struct evnc_vk_surface_context *surface;
};

typedef enum evnc_vk_status (*evnc_vk_resource_action)(
        struct evnc_vk_resources *, void *, VkResult *);

enum evnc_vk_status evnc_vk_with_resources(uint32_t width, uint32_t height,
        uint64_t staging_bytes, struct evnc_vk_report *report,
        evnc_vk_resource_action action, void *context);

/* Experimental typed RGBA8 storage image + indirect/storage staging buffer.
 * Same resource admission/ownership contract; never selects this recipe implicitly. */
enum evnc_vk_status evnc_vk_with_compute_resources(uint32_t width, uint32_t height,
        uint64_t staging_bytes, struct evnc_vk_report *report,
        evnc_vk_resource_action action, void *context);

/* Surface exists before queue selection. Platform window is caller-owned. */
struct evnc_vk_surface_context {
    VkInstance instance;
    VkPhysicalDevice physical;
    VkDevice device;
    VkQueue queue;
    uint32_t family;
    VkSurfaceKHR surface;
    PFN_vkGetInstanceProcAddr get_instance;
    PFN_vkGetDeviceProcAddr get_device;
    uint32_t width, height;
    uint32_t timestamp_bits;
    float timestamp_period;
    VkQueue decode_queue;
    uint32_t vendor_id, device_id, driver_version;
};
typedef VkResult (*evnc_vk_create_surface)(VkInstance, PFN_vkGetInstanceProcAddr,
        void *, VkSurfaceKHR *);
typedef enum evnc_vk_status (*evnc_vk_surface_action)(
        const struct evnc_vk_surface_context *, void *, VkResult *);
struct evnc_vk_surface_request {
    const char *extension;
    evnc_vk_create_surface create;
    void *platform;
    evnc_vk_surface_action action;
    void *context;
};
enum evnc_vk_status evnc_vk_with_surface(uint32_t width, uint32_t height,
        const struct evnc_vk_surface_request *request, int32_t *vk_result);
enum evnc_vk_status evnc_vk_with_surface_resources(uint32_t width, uint32_t height,
        uint64_t staging_bytes, const struct evnc_vk_surface_request *request,
        evnc_vk_resource_action action, void *context, int32_t *vk_result);
/* Cold-path detached platform owner, always destroyed after all child objects. */
struct evnc_vk_platform {
    struct evnc_vk_surface_context surface;
    void *loader;
    PFN_vkDestroyDevice destroy_device;
    PFN_vkDestroySurfaceKHR destroy_surface;
    PFN_vkDestroyInstance destroy_instance;
    VkImage image;
    VkBuffer staging;
    PFN_vkDestroyImage destroy_image;
    PFN_vkDestroyBuffer destroy_buffer;
    struct evnc_vk_report requirements;
};
enum evnc_vk_status evnc_vk_platform_open(uint32_t width, uint32_t height,
        const struct evnc_vk_surface_request *, struct evnc_vk_platform *, int32_t *);
enum evnc_vk_status evnc_vk_platform_open_texture(uint32_t width, uint32_t height,
        uint64_t staging_bytes, const struct evnc_vk_surface_request *, struct evnc_vk_platform *, int32_t *);
enum evnc_vk_status evnc_vk_platform_open_compute_texture(uint32_t width, uint32_t height,
        uint64_t staging_bytes, const struct evnc_vk_surface_request *, struct evnc_vk_platform *, int32_t *);
enum evnc_vk_status evnc_vk_platform_open_detached(uint32_t, uint32_t, const char *,
        struct evnc_vk_platform *, int32_t *);
void evnc_vk_platform_close(struct evnc_vk_platform *);
#endif
