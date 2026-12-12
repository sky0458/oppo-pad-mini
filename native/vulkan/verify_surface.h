/* SPDX-License-Identifier: MIT */
#ifndef EVNC_VULKAN_VERIFY_SURFACE_H
#define EVNC_VULKAN_VERIFY_SURFACE_H
#include "probe_internal.h"
#include "verify.h"
typedef enum evnc_vk_status (*evnc_vk_verify_draw)(const struct evnc_vk_resources *,
        VkDeviceMemory, uint8_t *, VkImageLayout, void *, VkResult *);
int32_t evnc_vk_verify_surface(uint32_t width, uint32_t height, uint64_t staging,
        evnc_vk_admit admit, void *context, const struct evnc_vk_surface_request *surface,
        evnc_vk_verify_draw draw, void *draw_context, int32_t *vk_result);
#endif
