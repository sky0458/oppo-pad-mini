/* SPDX-License-Identifier: MIT */
#ifndef EVNC_COMPUTE_UPLOAD_H
#define EVNC_COMPUTE_UPLOAD_H
#include "live_wsi.h"
#include <stdbool.h>

#define EVNC_COMPUTE_META_BYTES 1024u
/* Pixel words are native little-endian BGRA8; shader stores RGBA8.
 * std430 uint array layout, shared by the shader and indirect command.
 * The fixed tail of the existing mapped staging allocation holds metadata. */
struct evnc_compute_region {
    uint32_t x, y, width, height, pixel_word, end_group;
};
struct evnc_compute_meta {
    uint32_t dispatch[3], total_groups, region_count;
    struct evnc_vk_tile_grid grid;
    struct evnc_compute_region regions[EVNC_VK_MAX_BATCH_REGIONS];
};
struct evnc_compute_upload {
    VkDevice device;
    VkImageView view;
    VkDescriptorSetLayout set_layout;
    VkDescriptorPool descriptors;
    VkPipelineLayout layout;
    VkShaderModule shader;
    VkPipeline pipeline;
    VkCommandPool pool;
    VkCommandBuffer commands[2]; /* initial UNDEFINED and persistent GENERAL */
    PFN_vkDestroyImageView destroy_view;
    PFN_vkDestroyDescriptorSetLayout destroy_set_layout;
    PFN_vkDestroyDescriptorPool destroy_descriptors;
    PFN_vkDestroyPipelineLayout destroy_layout;
    PFN_vkDestroyShaderModule destroy_shader;
    PFN_vkDestroyPipeline destroy_pipeline;
    PFN_vkDestroyCommandPool destroy_pool;
};
/* No allocation, no driver calls; validates exact tile grid, packed bytes and disjoint geometry.
 * The caller may publish output only after success and staging-reuse proof. */
bool evnc_compute_meta_build(uint32_t width, uint32_t height, uint64_t staging_bytes,
        const struct evnc_vk_upload_batch *, struct evnc_compute_meta *);
/* Atom-aligned, non-overlapping payload and metadata flush ranges.
 * Return zero for invalid geometry; merge adjacent/overlapping atom ranges.
 * Size VK_WHOLE_SIZE is used only for a tail reaching the allocation end. */
uint32_t evnc_compute_flush_ranges(uint64_t staging_bytes, uint64_t allocation_bytes,
        uint64_t payload_bytes, uint64_t atom, VkDeviceMemory memory, VkMappedMemoryRange out[2]);
/* Create two immutable primary commands once; no pixel allocation.
 * Staging buffer must have STORAGE_BUFFER|INDIRECT_BUFFER usage and image
 * must be R8G8B8A8_UNORM, STORAGE|SAMPLED, on graphics+compute queue.
 * The complete staging buffer is bound; metadata is at size-1024. */
enum evnc_vk_status evnc_compute_upload_create(struct evnc_compute_upload *,
        VkDevice, uint32_t family, PFN_vkGetDeviceProcAddr, VkImage, VkBuffer,
        uint64_t staging_bytes, VkResult *);
/* All submitted work must be proven complete before destruction. */
void evnc_compute_upload_destroy(struct evnc_compute_upload *);
#endif
