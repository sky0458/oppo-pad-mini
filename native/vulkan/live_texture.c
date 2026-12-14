/* SPDX-License-Identifier: MIT */
#define _POSIX_C_SOURCE 200809L
#include "live_texture.h"
#include <string.h>
#include <stddef.h>
#include <time.h>

static uint64_t record_clock(void) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return 0;
    return (uint64_t)now.tv_sec * 1000000000u + (uint64_t)now.tv_nsec;
}
static void record_api(struct evnc_live_texture *t, uint64_t *total, uint64_t *calls, uint64_t start) {
    uint64_t end = record_clock();
    if (!start || end < start || UINT64_MAX - *total < end - start || *calls == UINT64_MAX) {
        t->transfer_api.valid = 0;
        return;
    }
    *total += end - start;
    ++*calls;
}

enum evnc_vk_status evnc_live_texture_create(struct evnc_live_texture *t, struct evnc_vk_platform *p,
        uint64_t capacity, const struct evnc_vk_memory_owner *owner,
        VkRenderPass pass, VkExtent2D extent, VkSurfaceTransformFlagBitsKHR transform, bool compute, VkResult *result) {
    t->platform = p;
    t->budget = *owner;
    t->compute = compute;
    if (compute && (capacity <= EVNC_COMPUTE_META_BYTES
            || capacity - EVNC_COMPUTE_META_BYTES < (uint64_t)p->surface.width * 4))
        return EVNC_VK_INVALID_ARGUMENT;
    t->capacity = capacity - (compute ? EVNC_COMPUTE_META_BYTES : 0);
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
    if (compute) {
        enum evnc_vk_status status = evnc_compute_upload_create(&t->compute_upload, device,
            r->queue_family, get, p->image, p->staging, capacity, result);
        if (status != EVNC_VK_OK) return status;
    }
    return evnc_desktop_pipeline_create(&t->pipeline, &p->surface, p->image,
        (VkFormat)r->format, pass, extent, transform,
        compute ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, result);
#undef CHECK
}
void evnc_live_texture_destroy(struct evnc_live_texture *t) {
    if (!t->platform) return;
    struct evnc_vk_platform *p = t->platform;
    VkDevice device = p->surface.device;
    evnc_compute_upload_destroy(&t->compute_upload);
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
    if (!t->admitted || t->transaction || !target
            || (seed ? (base != 0 || target < t->committed)
                     : (!t->valid || target <= t->committed || base != t->committed))) return false;
    t->transaction = true; t->seed = seed; t->target = target;
    t->transfer_api = (struct evnc_vk_transfer_record_timing){.valid = !t->compute};
    t->next_row = 0; t->changed = false;
    t->batch_mode = false; t->batch_remaining = 0;
    /* No partial transaction may be sampled, even if the previous texture
     * was valid. Abort invalidates it until a complete newer seed. */
    return true;
}
bool evnc_live_texture_check(const struct evnc_live_texture *t, const struct evnc_vk_upload *u) {
    if (t->compute || !t->transaction || t->batch_mode || !u || !u->width || !u->height) return false;
    const struct evnc_vk_surface_context *s = &t->platform->surface;
    if (u->x >= s->width || u->y >= s->height || u->width > s->width - u->x
            || u->height > s->height - u->y) return false;
    uint64_t row = (uint64_t)u->width * 4;
    if (row * u->height > t->capacity || u->stride < row
            || u->length < row || u->height - 1 > (u->length - row) / u->stride) return false;
    if (t->seed && (u->x || u->width != s->width || u->y != t->next_row)) return false;
    return true;
}
bool evnc_live_texture_begin_batch(struct evnc_live_texture *t, uint64_t base, uint64_t target,
        bool seed, uint64_t bytes) {
    if (!t->admitted || !bytes || bytes % 4) return false;
    const struct evnc_vk_surface_context *s = &t->platform->surface;
    const uint64_t row = (uint64_t)s->width * 4;
    if (!row || s->height > UINT64_MAX / row) return false;
    const uint64_t total = row * s->height;
    if (bytes > total || (seed && bytes != total)) return false;
    if (!evnc_live_texture_begin(t, base, target, seed)) return false;
    t->batch_mode = true; t->batch_remaining = bytes;
    return true;
}
bool evnc_live_texture_check_batch(const struct evnc_live_texture *t,
        const struct evnc_vk_upload_batch *batch) {
    if (!t->transaction || !t->batch_mode || !batch || !batch->regions
            || !batch->count || batch->count > EVNC_VK_MAX_BATCH_REGIONS
            || !batch->bytes || batch->bytes > t->capacity || batch->bytes > t->batch_remaining)
        return false;
    /* Reject an encoding mismatch before readiness, fill, or submission can
     * consume a mapped staging range. Transfer descriptors carry no grid. */
    const struct evnc_vk_tile_grid g=batch->grid;
    if (t->compute ? !evnc_vk_tile_grid_valid(g) : (g.width || g.height || g.phase)) return false;
    const struct evnc_vk_surface_context *s = &t->platform->surface;
    uint64_t offset = 0;
    uint32_t next = t->next_row;
    for (uint32_t i = 0; i < batch->count; ++i) {
        const struct evnc_vk_batch_region *r = &batch->regions[i];
        if (!r->width || !r->height || r->x >= s->width || r->y >= s->height
                || r->width > s->width-r->x || r->height > s->height-r->y
                || r->offset != offset) return false;
        const uint64_t row = (uint64_t)r->width * 4;
        if (r->height > (batch->bytes-offset)/row) return false;
        offset += row*r->height;
        if (t->seed) {
            if (r->x || r->width != s->width || r->y != next) return false;
            next += r->height;
        } else {
            // All earlier rectangles already passed extent/overflow checks.
            // Reject overlapping destination writes within one Vulkan copy.
            for (uint32_t j = 0; j < i; ++j) {
                const struct evnc_vk_batch_region *p = &batch->regions[j];
                if (r->x < p->x+p->width && p->x < r->x+r->width
                        && r->y < p->y+p->height && p->y < r->y+r->height) return false;
            }
        }
    }
    return offset == batch->bytes;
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
    if (t->compute) {
        VkMappedMemoryRange ranges[2];
        uint32_t count = evnc_compute_flush_ranges(t->capacity + EVNC_COMPUTE_META_BYTES,
            t->platform->requirements.staging_bytes, bytes, atom, t->staging_memory, ranges);
        if (!count) return VK_ERROR_UNKNOWN;
        return t->flush(t->platform->surface.device, count, ranges);
    }
    uint64_t rem = bytes % atom;
    uint64_t padded = rem ? bytes + atom - rem : bytes;
    const VkMappedMemoryRange range = {
        .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = t->staging_memory, .offset = 0,
        .size = padded >= t->platform->requirements.staging_bytes ? VK_WHOLE_SIZE : padded
    };
    return t->flush(t->platform->surface.device, 1, &range);
}
static void record_transfer_barrier(struct evnc_live_texture *t, VkCommandBuffer cmd) {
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
    uint64_t start = record_clock();
    t->barrier(cmd, source_stage, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &image);
    record_api(t, &t->transfer_api.to_transfer_ns, &t->transfer_api.to_transfer_calls, start);
}
void evnc_live_texture_record(struct evnc_live_texture *t, VkCommandBuffer cmd, const struct evnc_vk_upload *u) {
    record_transfer_barrier(t, cmd);
    const VkBufferImageCopy region = {.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .imageOffset = {(int32_t)u->x, (int32_t)u->y, 0}, .imageExtent = {u->width, u->height, 1}};
    uint64_t start = record_clock();
    t->copy(cmd, t->platform->staging, t->platform->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
    record_api(t, &t->transfer_api.copy_ns, &t->transfer_api.copy_calls, start);
}
void evnc_live_texture_record_batch(struct evnc_live_texture *t, VkCommandBuffer cmd,
        const struct evnc_vk_upload_batch *batch) {
    // Only called after full validation; no heap allocation and one barrier/copy.
    VkBufferImageCopy regions[EVNC_VK_MAX_BATCH_REGIONS];
    for (uint32_t i = 0; i < batch->count; ++i) {
        const struct evnc_vk_batch_region *r = &batch->regions[i];
        regions[i] = (VkBufferImageCopy){.bufferOffset = r->offset,
            .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .imageOffset = {(int32_t)r->x, (int32_t)r->y, 0}, .imageExtent = {r->width, r->height, 1}};
    }
    record_transfer_barrier(t, cmd);
    uint64_t start = record_clock();
    t->copy(cmd, t->platform->staging, t->platform->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        batch->count, regions);
    record_api(t, &t->transfer_api.copy_ns, &t->transfer_api.copy_calls, start);
}
void evnc_live_texture_record_sample(struct evnc_live_texture *t, VkCommandBuffer cmd, bool after_upload) {
    if (!after_upload && t->layout != VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) return;
    const VkImageMemoryBarrier image = {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_SHADER_READ_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = t->platform->image, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
    /* Ordinary redraw after commit must not mutate the accepted upload sample. */
    uint64_t start = t->transaction ? record_clock() : 0;
    t->barrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
        0, 0, NULL, 0, NULL, 1, &image);
    if (t->transaction)
        record_api(t, &t->transfer_api.to_sample_ns, &t->transfer_api.to_sample_calls, start);
}
void evnc_live_texture_uploaded(struct evnc_live_texture *t, const struct evnc_vk_upload *u) {
    t->layout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    t->changed = true;
    if (t->seed) t->next_row += u->height;
    uint64_t bytes = (uint64_t)u->width * u->height * 4;
    t->uploaded_bytes = UINT64_MAX - t->uploaded_bytes < bytes ? UINT64_MAX : t->uploaded_bytes + bytes;
}
void evnc_live_texture_uploaded_batch(struct evnc_live_texture *t, const struct evnc_vk_upload_batch *batch) {
    t->layout = t->compute ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    t->changed = true;
    if (t->seed) for (uint32_t i = 0; i < batch->count; ++i) t->next_row += batch->regions[i].height;
    t->batch_remaining -= batch->bytes;
    t->uploaded_bytes = UINT64_MAX - t->uploaded_bytes < batch->bytes ? UINT64_MAX : t->uploaded_bytes + batch->bytes;
}
bool evnc_live_texture_commit(struct evnc_live_texture *t) {
    if (!t->transaction || !t->changed || (t->batch_mode && t->batch_remaining)
            || (t->seed && t->next_row != t->platform->surface.height))
        return false;
    t->committed = t->target; t->transaction = false; t->valid = true;
    return true;
}
void evnc_live_texture_abort(struct evnc_live_texture *t) {
    if (t->transaction) {t->transaction = false; t->valid = false;}
}
