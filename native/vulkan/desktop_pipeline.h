/* SPDX-License-Identifier: MIT */
#ifndef EVNC_DESKTOP_PIPELINE_H
#define EVNC_DESKTOP_PIPELINE_H
#include "probe_internal.h"
struct evnc_desktop_pipeline {
    VkDevice device;
    VkImageView view;
    VkSampler sampler;
    VkDescriptorSetLayout set_layout;
    VkDescriptorPool descriptors;
    VkDescriptorSet set;
    VkPipelineLayout layout;
    VkShaderModule vert, frag;
    VkPipeline pipeline;
    PFN_vkDestroyImageView destroy_view;
    PFN_vkDestroySampler destroy_sampler;
    PFN_vkDestroyDescriptorSetLayout destroy_set_layout;
    PFN_vkDestroyDescriptorPool destroy_descriptors;
    PFN_vkDestroyPipelineLayout destroy_layout;
    PFN_vkDestroyShaderModule destroy_module;
    PFN_vkDestroyPipeline destroy_pipeline;
    PFN_vkCmdPipelineBarrier barrier;
    PFN_vkCmdBindPipeline bind_pipeline;
    PFN_vkCmdBindDescriptorSets bind_sets;
    PFN_vkCmdDraw draw;
};
enum evnc_vk_status evnc_desktop_pipeline_create(struct evnc_desktop_pipeline *,
        const struct evnc_vk_surface_context *, VkImage, VkFormat, VkRenderPass, VkExtent2D,
        VkSurfaceTransformFlagBitsKHR, VkImageLayout, VkResult *);
struct evnc_uvpp_arena;
enum evnc_vk_status evnc_desktop_pipeline_direct(struct evnc_desktop_pipeline *,
        const struct evnc_vk_surface_context *, const struct evnc_uvpp_arena *, VkRenderPass,
        VkExtent2D, VkSurfaceTransformFlagBitsKHR, VkResult *);
void evnc_desktop_pipeline_record(const struct evnc_desktop_pipeline *, VkCommandBuffer);
void evnc_desktop_pipeline_destroy(struct evnc_desktop_pipeline *);
#endif
