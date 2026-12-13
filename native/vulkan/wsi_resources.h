/* SPDX-License-Identifier: MIT */
#ifndef EVNC_WSI_RESOURCES_H
#define EVNC_WSI_RESOURCES_H
#include "wsi.h"
#include <stdbool.h>
#define EVNC_WSI_MAX_IMAGES 8u
struct evnc_wsi_slot {
    VkImageView view;
    VkFramebuffer framebuffer;
    VkSemaphore rendered;
    VkFence presented;
    bool pending, seen;
};
struct evnc_wsi_resources {
    VkDevice device;
    VkSwapchainKHR swapchain;
    VkRenderPass renderpass;
    VkCommandPool pool;
    VkCommandBuffer command;
    VkFence submitted;
    VkSemaphore acquired;
    VkImage images[EVNC_WSI_MAX_IMAGES];
    struct evnc_wsi_slot slots[EVNC_WSI_MAX_IMAGES];
    uint32_t count;
    VkExtent2D extent;
    VkExtent2D surface_extent;
    VkSurfaceTransformFlagBitsKHR current_transform, pre_transform, texture_transform;
    VkFormat format;
    PFN_vkCreateSwapchainKHR create_swapchain;
    PFN_vkDestroySwapchainKHR destroy_swapchain;
    PFN_vkGetSwapchainImagesKHR get_images;
    PFN_vkCreateImageView create_view;
    PFN_vkDestroyImageView destroy_view;
    PFN_vkCreateRenderPass create_renderpass;
    PFN_vkDestroyRenderPass destroy_renderpass;
    PFN_vkCreateFramebuffer create_framebuffer;
    PFN_vkDestroyFramebuffer destroy_framebuffer;
    PFN_vkCreateCommandPool create_pool;
    PFN_vkDestroyCommandPool destroy_pool;
    PFN_vkAllocateCommandBuffers allocate_command;
    PFN_vkResetCommandPool reset_pool;
    PFN_vkBeginCommandBuffer begin;
    PFN_vkEndCommandBuffer end;
    PFN_vkCmdBeginRenderPass begin_pass;
    PFN_vkCmdEndRenderPass end_pass;
    PFN_vkCreateSemaphore create_semaphore;
    PFN_vkDestroySemaphore destroy_semaphore;
    PFN_vkCreateFence create_fence;
    PFN_vkDestroyFence destroy_fence;
    PFN_vkResetFences reset_fences;
    PFN_vkWaitForFences wait;
    PFN_vkAcquireNextImageKHR acquire;
    PFN_vkQueueSubmit submit;
    PFN_vkQueuePresentKHR present;
    PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR capabilities;
    PFN_vkGetPhysicalDeviceSurfaceFormatsKHR formats;
    PFN_vkGetFenceStatus fence_status;
    PFN_vkReleaseSwapchainImagesEXT release_images;
};
enum evnc_vk_status evnc_wsi_resources_create(struct evnc_wsi_resources *,
        const struct evnc_vk_surface_context *, bool readback, bool textured,
        VkSurfaceTransformFlagBitsKHR test_transform, struct evnc_vk_wsi_report *, VkResult *);
/* Only when all submissions/acquires/presents are proven retired. */
void evnc_wsi_resources_destroy(struct evnc_wsi_resources *);
#endif
