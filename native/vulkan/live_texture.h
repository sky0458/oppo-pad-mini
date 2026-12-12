/* SPDX-License-Identifier: MIT */
#ifndef EVNC_LIVE_TEXTURE_H
#define EVNC_LIVE_TEXTURE_H
#include "desktop_pipeline.h"
#include "live_wsi.h"
#include "compute_upload.h"
#include <stdbool.h>

struct evnc_live_texture {
    struct evnc_vk_platform *platform;
    struct evnc_desktop_pipeline pipeline;
    struct evnc_compute_upload compute_upload;
    bool compute;
    struct evnc_vk_memory_owner budget;
    VkDeviceMemory image_memory, staging_memory;
    uint8_t *mapped;
    uint64_t capacity;
    uint64_t committed, target, uploaded_bytes, batch_remaining;
    uint32_t next_row;
    bool admitted, transaction, seed, valid, changed, batch_mode;
    VkImageLayout layout;
    struct evnc_vk_transfer_record_timing transfer_api;
    PFN_vkFreeMemory free_memory;
    PFN_vkUnmapMemory unmap;
    PFN_vkFlushMappedMemoryRanges flush;
    PFN_vkCmdPipelineBarrier barrier;
    PFN_vkCmdCopyBufferToImage copy;
#ifdef EVNC_LIVE_TEST
    PFN_vkCmdCopyImageToBuffer readback;
    PFN_vkInvalidateMappedMemoryRanges invalidate;
#endif
};
enum evnc_vk_status evnc_live_texture_create(struct evnc_live_texture *, struct evnc_vk_platform *,
    uint64_t, const struct evnc_vk_memory_owner *, VkRenderPass, VkExtent2D, VkSurfaceTransformFlagBitsKHR, bool compute, VkResult *);
/* Destroy child objects and allocations only after proven idle; return the
 * admission ticket after freeing both allocations. */
void evnc_live_texture_destroy(struct evnc_live_texture *);
bool evnc_live_texture_begin(struct evnc_live_texture *, uint64_t base, uint64_t target, bool seed);
bool evnc_live_texture_check(const struct evnc_live_texture *, const struct evnc_vk_upload *);
bool evnc_live_texture_begin_batch(struct evnc_live_texture *, uint64_t, uint64_t, bool, uint64_t);
bool evnc_live_texture_check_batch(const struct evnc_live_texture *, const struct evnc_vk_upload_batch *);
void evnc_live_texture_copy(struct evnc_live_texture *, const struct evnc_vk_upload *);
VkResult evnc_live_texture_flush(struct evnc_live_texture *, uint64_t bytes);
void evnc_live_texture_record(struct evnc_live_texture *, VkCommandBuffer, const struct evnc_vk_upload *);
void evnc_live_texture_record_batch(struct evnc_live_texture *, VkCommandBuffer, const struct evnc_vk_upload_batch *);
/* Only a committed texture may be sampled. Record the final transition
 * before the render pass; publish the layout only after queue acceptance. */
void evnc_live_texture_record_sample(struct evnc_live_texture *, VkCommandBuffer, bool after_upload);
void evnc_live_texture_uploaded(struct evnc_live_texture *, const struct evnc_vk_upload *);
void evnc_live_texture_uploaded_batch(struct evnc_live_texture *, const struct evnc_vk_upload_batch *);
bool evnc_live_texture_commit(struct evnc_live_texture *);
void evnc_live_texture_abort(struct evnc_live_texture *);
#endif
