/* SPDX-License-Identifier: MIT */
#ifndef EVNC_VULKAN_SAMPLE_H
#define EVNC_VULKAN_SAMPLE_H
#include "verify_surface.h"
#include "wsi.h"
struct evnc_vk_sample_report {
    struct evnc_vk_wsi_report wsi;
    uint64_t verified_pixels;
};
enum evnc_vk_status evnc_vk_sample_present(const struct evnc_vk_resources *,
        VkDeviceMemory, uint8_t *, VkImageLayout, void *, VkResult *);
#endif
