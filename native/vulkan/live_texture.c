/* SPDX-License-Identifier: MIT */
#include "live_texture.h"
#include <string.h>
#include <stddef.h>

enum evnc_vk_status evnc_live_texture_create(struct evnc_live_texture *t, struct evnc_vk_platform *p,
        uint64_t capacity, const struct evnc_vk_memory_owner *owner,
        VkRenderPass pass, VkExtent2D extent, VkSurfaceTransformFlagBitsKHR transform, VkResult *result) {
    t->platform = p;
    t->budget = *owner;
    t->capacity = capacity;
    const struct evnc_vk_report *r = &p->requirements;
    if (!r->non_coherent_atom_size || r->non_coherent_atom_size > r->staging_bytes)
        return EVNC_VK_MEMORY_TYPE_UNSUPPORTED;
    if (r->image_heap_index == r->staging_heap_index
            && r->staging_bytes > r->image_heap_bytes - r->image_bytes)
        return EVNC_VK_MEMORY_TYPE_UNSUPPORTED;
    VkDevice device = p->surface.device;
    PFN_vkGetDeviceProcAddr get = p->surface.get_device;
#define LOAD(type, name) PFN_##type name = (PFN_##type)get(device, #type); if (!name) return EVNC_VK_MISSING_ENTRY
#define FIELD(type, name) t->name = (PFN_##type)get(device, #type); if (!t->name) return EVNC_VK_MISSING_ENTRY
    FIELD(vkFreeMemory, free_memory);
    FIELD(vkUnmapMemory, unmap);
    FIELD(vkFlushMappedMemoryRanges, flush);
    FIELD(vkCmdPipelineBarrier, barrier);
    FIELD(vkCmdCopyBufferToImage, copy);
#ifdef EVNC_LIVE_TEST
    FIELD(vkCmdCopyImageToBuffer, readback);
    FIELD(vkInvalidateMappedMemoryRanges, invalidate);
#endif
    LOAD(vkAllocateMemory, allocate);
    LOAD(vkBindImageMemory, bind_image);
    LOAD(vkBindBufferMemory, bind_buffer);
    LOAD(vkMapMemory, map);
#undef LOAD
#undef FIELD
    if (owner->reserve(owner->context, r->image_bytes, r->staging_bytes) != 0)
        return EVNC_VK_BUDGET_REJECTED;
    t->admitted = true;
#define CHECK(call) do { *result = (call); if (*result != VK_SUCCESS) return EVNC_VK_DRIVER_FAILURE; } while (0)
    const VkMemoryDedicatedAllocateInfo image = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, .image = p->image
    };
    const VkMemoryAllocateInfo image_info = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .pNext = (r->image_dedicated_required || r->image_dedicated_preferred) ? &image : NULL,
        .allocationSize = r->image_bytes, .memoryTypeIndex = r->image_memory_type
    };
    CHECK(allocate(device, &image_info, NULL, &t->image_memory));
    CHECK(bind_image(device, p->image, t->image_memory, 0));
    const VkMemoryDedicatedAllocateInfo buffer = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, .buffer = p->staging
    };
    const VkMemoryAllocateInfo buffer_info = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .pNext = (r->staging_dedicated_required || r->staging_dedicated_preferred) ? &buffer : NULL,
        .allocationSize = r->staging_bytes, .memoryTypeIndex = r->staging_memory_type
    };
    CHECK(allocate(device, &buffer_info, NULL, &t->staging_memory));
    CHECK(bind_buffer(device, p->staging, t->staging_memory, 0));
    void *mapped = NULL;
    CHECK(map(device, t->staging_memory, 0, VK_WHOLE_SIZE, 0, &mapped));
    t->mapped = mapped;
    if (!t->mapped) return EVNC_VK_DRIVER_FAILURE;
    return evnc_desktop_pipeline_create(&t->pipeline, &p->surface, p->image,
        (VkFormat)r->format, pass, extent, transform, result);
#undef CHECK
}
void evnc_live_texture_destroy(struct evnc_live_texture *t) {
    if (!t->platform) return;
    struct evnc_vk_platform *p = t->platform;
    VkDevice device = p->surface.device;
    evnc_desktop_pipeline_destroy(&t->pipeline);
    if (t->mapped) t->unmap(device, t->staging_memory);
    if (p->staging) {p->destroy_buffer(device, p->staging, NULL); p->staging = VK_NULL_HANDLE;}
    if (p->image) {p->destroy_image(device, p->image, NULL); p->image = VK_NULL_HANDLE;}
    if (t->staging_memory) t->free_memory(device, t->staging_memory, NULL);
    if (t->image_memory) t->free_memory(device, t->image_memory, NULL);
    if (t->admitted) t->budget.release(t->budget.context);
    memset(t, 0, sizeof(*t));
}
bool evnc_live_texture_begin(struct evnc_live_texture *t, uint64_t base, uint64_t target, bool seed) {
    if (!t->admitted || t->transaction || !target || target <= t->committed
            || (seed ? base != 0 : (!t->valid || base != t->committed))) return false;
    t->transaction = true; t->seed = seed; t->target = target;
    t->next_row = 0; t->changed = false;
    /* No partial transaction may be sampled, even if the previous texture
     * was valid. Abort invalidates it until a complete newer seed. */
    return true;
}
bool evnc_live_texture_check(const struct evnc_live_texture *t, const struct evnc_vk_upload *u) {
    if (!t->transaction || !u || !u->width || !u->height) return false;
    const struct evnc_vk_surface_context *s = &t->platform->surface;
    if (u->x >= s->width || u->y >= s->height || u->width > s->width - u->x
            || u->height > s->height - u->y) return false;
    uint64_t row = (uint64_t)u->width * 4;
    if (row * u->height > t->capacity || u->stride < row
            || u->length < row || u->height - 1 > (u->length - row) / u->stride) return false;
    if (t->seed && (u->x || u->width != s->width || u->y != t->next_row)) return false;
    return true;
}
void evnc_live_texture_copy(struct evnc_live_texture *t, const struct evnc_vk_upload *u) {
    size_t row = (size_t)u->width * 4;
    const uint8_t *src = u->pixels;
    if (u->stride == row) memcpy(t->mapped, src, row * u->height);
    else for (uint32_t y = 0; y < u->height; ++y)
        memcpy(t->mapped + (size_t)y * row, src + (size_t)y * u->stride, row);
}
VkResult evnc_live_texture_flush(struct evnc_live_texture *t, uint64_t bytes) {
    if (!bytes || bytes > t->capacity) return VK_ERROR_UNKNOWN;
    if (t->platform->requirements.staging_host_coherent) return VK_SUCCESS;
    /* Round used bytes up to atom; VK_WHOLE_SIZE handles a non-aligned tail. */
    uint64_t atom = t->platform->requirements.non_coherent_atom_size;
    uint64_t rem = bytes % atom;
    uint64_t padded = rem ? bytes + atom - rem : bytes;
    const VkMappedMemoryRange range = {
        .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = t->staging_memory, .offset = 0,
        .size = padded >= t->platform->requirements.staging_bytes ? VK_WHOLE_SIZE : padded
    };
    return t->flush(t->platform->surface.device, 1, &range);
}
void evnc_live_texture_record(struct evnc_live_texture *t, VkCommandBuffer cmd, const struct evnc_vk_upload *u) {
    /* Keep the single persistent texture in TRANSFER_DST across a complete
     * transaction. Preserve write-after-write ordering for arbitrary overlapping
     * diagnostic uploads; no intermediate shader layout transition is needed. */
    VkPipelineStageFlags source_stage = VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
    VkAccessFlags source_access = 0;
    if (t->layout == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) {
        source_stage = VK_PIPELINE_STAGE_TRANSFER_BIT;
        source_access = VK_ACCESS_TRANSFER_WRITE_BIT;
    } else if (t->layout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        source_stage = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT;
        source_access = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT;
    }
    const VkImageMemoryBarrier image = {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = source_access,
        .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .oldLayout = t->layout,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = t->platform->image, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
    t->barrier(cmd, source_stage, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &image);
    const VkBufferImageCopy region = {.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .imageOffset = {(int32_t)u->x, (int32_t)u->y, 0}, .imageExtent = {u->width, u->height, 1}};
    t->copy(cmd, t->platform->staging, t->platform->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
}
void evnc_live_texture_record_sample(const struct evnc_live_texture *t, VkCommandBuffer cmd, bool after_upload) {
    if (!after_upload && t->layout != VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) return;
    const VkImageMemoryBarrier image = {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_SHADER_READ_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = t->platform->image, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
    t->barrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
        0, 0, NULL, 0, NULL, 1, &image);
}
void evnc_live_texture_uploaded(struct evnc_live_texture *t, const struct evnc_vk_upload *u) {
    t->layout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    t->changed = true;
    if (t->seed) t->next_row += u->height;
    uint64_t bytes = (uint64_t)u->width * u->height * 4;
    t->uploaded_bytes = UINT64_MAX - t->uploaded_bytes < bytes ? UINT64_MAX : t->uploaded_bytes + bytes;
}
bool evnc_live_texture_commit(struct evnc_live_texture *t) {
    if (!t->transaction || !t->changed || (t->seed && t->next_row != t->platform->surface.height))
        return false;
    t->committed = t->target; t->transaction = false; t->valid = true;
    return true;
}
void evnc_live_texture_abort(struct evnc_live_texture *t) {
    if (t->transaction) {t->transaction = false; t->valid = false;}
}
