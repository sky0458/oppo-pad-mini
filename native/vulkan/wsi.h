/* SPDX-License-Identifier: MIT */
#ifndef EVNC_VULKAN_WSI_H
#define EVNC_VULKAN_WSI_H
#include "probe_internal.h"

struct evnc_vk_wsi_report {
    uint32_t width, height, image_count, format, present_mode, transform, alpha;
    uint32_t presented, retired, reacquired;
    uint64_t logical_swapchain_bytes;
    int32_t vk_result;
};
/* ISOLATED DIAGNOSTIC ONLY: fail-stop on ambiguous outstanding GPU work.
 * Never call from the application process; no production JNI export. */
enum evnc_vk_status evnc_vk_wsi_diagnostic(uint32_t width, uint32_t height,
        uint32_t frames, const char *extension, evnc_vk_create_surface create,
        void *platform, struct evnc_vk_wsi_report *report);
/* Diagnostic draw hooks, synchronous and confined to execute(). No owner or
 * pointer escapes. Setup must leave cleanup safe even on partial failure. */
struct evnc_vk_wsi_draw {
    void *context;
    enum evnc_vk_status (*setup)(void *, const struct evnc_vk_surface_context *,
            VkRenderPass, VkFormat, VkExtent2D, VkResult *);
    void (*prepare)(void *, VkCommandBuffer);
    void (*record)(void *, VkCommandBuffer, uint32_t);
    void (*readback)(void *, VkCommandBuffer, VkImage);
    enum evnc_vk_status (*verify)(void *, VkResult *);
    void (*destroy)(void *);
};
enum evnc_vk_status evnc_vk_wsi_draw_diagnostic(const struct evnc_vk_surface_context *,
        uint32_t frames, const struct evnc_vk_wsi_draw *, struct evnc_vk_wsi_report *, VkResult *);
#endif
