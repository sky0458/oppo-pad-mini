/* SPDX-License-Identifier: MIT
 * A1b isolated Vulkan transfer oracle, not a production renderer.
 * One optimal image, one bounded bidirectional mapped buffer, one command
 * buffer and one fence. No second texture or host framebuffer.
 */
#include "probe_internal.h"
#include "verify.h"
#include "verify_surface.h"
#include "pattern.h"
#include <stdbool.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>

struct verify_request {
    evnc_vk_admit admit;
    void *context;
    uint32_t fail_after;
    evnc_vk_verify_draw draw;
    void *draw_context;
};

struct transfer {
    const struct evnc_vk_resources *r;
    VkDeviceMemory memory;
    uint8_t *mapped;
    VkCommandPool pool;
    VkCommandBuffer cmd;
    VkFence fence;
    VkImageLayout layout;
    PFN_vkResetCommandPool reset_pool;
    PFN_vkResetFences reset_fences;
    PFN_vkBeginCommandBuffer begin;
    PFN_vkEndCommandBuffer end;
    PFN_vkCmdPipelineBarrier barrier;
    PFN_vkCmdCopyBufferToImage upload;
    PFN_vkCmdCopyImageToBuffer download;
    PFN_vkFlushMappedMemoryRanges flush;
    PFN_vkInvalidateMappedMemoryRanges invalidate;
    PFN_vkQueueSubmit submit;
    PFN_vkWaitForFences wait;
};

/* All geometry is bounded by the checked probe and the region/chunk planner.
 * No pointer escapes mapped memory. For diagnostic coverage always flush and
 * invalidate the whole allocation (also legal for coherent memory); the
 * future hot path will flush only aligned non-coherent used ranges. */
static enum evnc_vk_status copy_chunk(struct transfer *t, struct region area,
        bool upload, bool updated, struct region changed, VkResult *result) {
    const struct evnc_vk_resources *r = t->r;
    uint64_t bytes = (uint64_t)area.w * area.h * 4;
    if (!bytes || bytes > r->staging_capacity || bytes > SIZE_MAX) return EVNC_VK_INVALID_ARGUMENT;
    VkMappedMemoryRange range = {
        .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = t->memory,
        .offset = 0, .size = VK_WHOLE_SIZE
    };
    if (upload) {
        for (uint32_t y = 0; y < area.h; ++y)
            for (uint32_t x = 0; x < area.w; ++x)
                pixel(area.x + x, area.y + y, updated, r->report->format,
                      t->mapped + ((size_t)y * area.w + x) * 4);
        *result = t->flush(r->device, 1, &range);
        if (*result != VK_SUCCESS) return EVNC_VK_DRIVER_FAILURE;
    }
#define RUN(call) do { *result = (call); if (*result != VK_SUCCESS) return EVNC_VK_DRIVER_FAILURE; } while (0)
    RUN(t->reset_pool(r->device, t->pool, 0));
    RUN(t->reset_fences(r->device, 1, &t->fence));
    const VkCommandBufferBeginInfo begin_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT
    };
    RUN(t->begin(t->cmd, &begin_info));
    VkImageLayout next = upload ? VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL : VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    VkAccessFlags access = upload ? VK_ACCESS_TRANSFER_WRITE_BIT : VK_ACCESS_TRANSFER_READ_BIT;
    VkAccessFlags prior_access = t->layout == VK_IMAGE_LAYOUT_UNDEFINED ? 0 :
        (t->layout == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL ? VK_ACCESS_TRANSFER_WRITE_BIT : VK_ACCESS_TRANSFER_READ_BIT);
    VkImageMemoryBarrier image_barrier = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = prior_access, .dstAccessMask = access,
        .oldLayout = t->layout, .newLayout = next,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = *r->image,
        .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}
    };
    t->barrier(t->cmd, t->layout == VK_IMAGE_LAYOUT_UNDEFINED
        ? VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT : VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &image_barrier);
    const VkBufferImageCopy copy = {
        .bufferOffset = 0, .bufferRowLength = 0, .bufferImageHeight = 0,
        .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .imageOffset = {(int32_t)area.x, (int32_t)area.y, 0},
        .imageExtent = {area.w, area.h, 1}
    };
    if (upload) {
        /* Flush and queue submit make host writes available to the device. */
        t->upload(t->cmd, *r->staging, *r->image, next, 1, &copy);
    } else {
        t->download(t->cmd, *r->image, next, *r->staging, 1, &copy);
        const VkBufferMemoryBarrier host = {
            .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
            .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .buffer = *r->staging, .offset = 0, .size = bytes
        };
        t->barrier(t->cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                   0, 0, NULL, 1, &host, 0, NULL);
    }
    RUN(t->end(t->cmd));
    const VkSubmitInfo submit_info = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount = 1, .pCommandBuffers = &t->cmd
    };
    RUN(t->submit(r->queue, 1, &submit_info, t->fence));
    *result = t->wait(r->device, 1, &t->fence, VK_TRUE, 10000000000ull);
    if (*result == VK_ERROR_DEVICE_LOST) return EVNC_VK_DRIVER_FAILURE;
    /* Test process only: cannot safely return and destroy a resource that
     * might still be in use. The outer timeout also fails CI on a hung driver.
     * Production retirement/device recovery will be implemented separately. */
    if (*result != VK_SUCCESS) abort();
    t->layout = next;
    if (!upload) {
        RUN(t->invalidate(r->device, 1, &range));
        for (uint32_t y = 0; y < area.h; ++y) {
            for (uint32_t x = 0; x < area.w; ++x) {
                uint8_t expected[4];
                uint32_t px = area.x + x, py = area.y + y;
                pixel(px, py, updated && contains(changed, px, py), r->report->format, expected);
                if (memcmp(t->mapped + ((size_t)y * area.w + x) * 4, expected, 4) != 0)
                    return EVNC_VK_PIXEL_MISMATCH;
            }
        }
    }
    return EVNC_VK_OK;
#undef RUN
}

static enum evnc_vk_status copy_region(struct transfer *t, struct region area,
        bool upload, bool updated, struct region changed, uint32_t fail_after, VkResult *result) {
    if (!area.w || !area.h || area.x >= t->r->width || area.y >= t->r->height
            || area.w > t->r->width - area.x || area.h > t->r->height - area.y)
        return EVNC_VK_INVALID_ARGUMENT;
    uint64_t rows = t->r->staging_capacity / ((uint64_t)area.w * 4);
    if (!rows) return EVNC_VK_INVALID_ARGUMENT;
    for (uint32_t offset = 0; offset < area.h;) {
        uint32_t height = (uint32_t)(rows < area.h - offset ? rows : area.h - offset);
        struct region chunk = {area.x, area.y + offset, area.w, height};
        enum evnc_vk_status status = copy_chunk(t, chunk, upload, updated, changed, result);
        if (status != EVNC_VK_OK) return status;
        if (fail_after == 9) return EVNC_VK_INJECTED_FAILURE;
        offset += height;
    }
    return EVNC_VK_OK;
}

static enum evnc_vk_status verify_resources(struct evnc_vk_resources *r, void *context, VkResult *result) {
    struct verify_request *request = context;
    const struct evnc_vk_report *report = r->report;
    if (r->staging_capacity < (uint64_t)r->width * 4) return EVNC_VK_INVALID_ARGUMENT;
    if (report->image_heap_index == report->staging_heap_index
            && report->staging_bytes > report->image_heap_bytes - report->image_bytes)
        return EVNC_VK_MEMORY_TYPE_UNSUPPORTED;
    /* The Rust owner computes and holds the two actual-size tickets. The
     * memory type/heap choice is from these same unbound Vulkan objects. */
    if (request->admit(request->context, report->image_bytes, report->staging_bytes) != 0)
        return EVNC_VK_BUDGET_REJECTED;
    if (request->fail_after == 1) return EVNC_VK_INJECTED_FAILURE;

    VkDevice device = r->device;
    PFN_vkGetDeviceProcAddr get = r->get_device;
    enum evnc_vk_status status = EVNC_VK_MISSING_ENTRY;
    VkDeviceMemory image_memory = VK_NULL_HANDLE;
    struct transfer t = {.r = r, .layout = VK_IMAGE_LAYOUT_UNDEFINED};
#define RESOLVE(type, name) PFN_##type name = (PFN_##type)get(device, #type)
    RESOLVE(vkDestroyImage, destroy_image);
    RESOLVE(vkDestroyBuffer, destroy_buffer);
    RESOLVE(vkFreeMemory, free_memory);
    RESOLVE(vkUnmapMemory, unmap);
    RESOLVE(vkDestroyCommandPool, destroy_pool);
    RESOLVE(vkDestroyFence, destroy_fence);
    if (!destroy_image || !destroy_buffer || !free_memory || !unmap || !destroy_pool || !destroy_fence)
        return EVNC_VK_MISSING_ENTRY;
#define LOAD(type, name) RESOLVE(type, name); if (!name) goto cleanup
#define LOAD_TRANSFER(type, field) t.field = (PFN_##type)get(device, #type); if (!t.field) goto cleanup
    LOAD(vkAllocateMemory, allocate);
    LOAD(vkBindImageMemory, bind_image);
    LOAD(vkBindBufferMemory, bind_buffer);
    LOAD(vkMapMemory, map);
    LOAD(vkCreateCommandPool, create_pool);
    LOAD(vkAllocateCommandBuffers, allocate_commands);
    LOAD(vkCreateFence, create_fence);
    LOAD_TRANSFER(vkResetCommandPool, reset_pool);
    LOAD_TRANSFER(vkResetFences, reset_fences);
    LOAD_TRANSFER(vkBeginCommandBuffer, begin);
    LOAD_TRANSFER(vkEndCommandBuffer, end);
    LOAD_TRANSFER(vkCmdPipelineBarrier, barrier);
    LOAD_TRANSFER(vkCmdCopyBufferToImage, upload);
    LOAD_TRANSFER(vkCmdCopyImageToBuffer, download);
    LOAD_TRANSFER(vkFlushMappedMemoryRanges, flush);
    LOAD_TRANSFER(vkInvalidateMappedMemoryRanges, invalidate);
    LOAD_TRANSFER(vkQueueSubmit, submit);
    LOAD_TRANSFER(vkWaitForFences, wait);
#undef LOAD_TRANSFER
#undef LOAD
#undef RESOLVE

#define CHECK(call) do { *result = (call); if (*result != VK_SUCCESS) {status = EVNC_VK_DRIVER_FAILURE; goto cleanup;} } while (0)
#define INJECT(stage) do { if (request->fail_after == (stage)) {status = EVNC_VK_INJECTED_FAILURE; goto cleanup;} } while (0)
    const VkMemoryDedicatedAllocateInfo dedicated_image = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, .image = *r->image
    };
    const VkMemoryAllocateInfo image_info = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .pNext = (report->image_dedicated_required || report->image_dedicated_preferred) ? &dedicated_image : NULL,
        .allocationSize = report->image_bytes, .memoryTypeIndex = report->image_memory_type
    };
    CHECK(allocate(device, &image_info, NULL, &image_memory));
    INJECT(2);
    CHECK(bind_image(device, *r->image, image_memory, 0));
    INJECT(3);
    const VkMemoryDedicatedAllocateInfo dedicated_buffer = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, .buffer = *r->staging
    };
    const VkMemoryAllocateInfo buffer_info = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .pNext = (report->staging_dedicated_required || report->staging_dedicated_preferred) ? &dedicated_buffer : NULL,
        .allocationSize = report->staging_bytes, .memoryTypeIndex = report->staging_memory_type
    };
    CHECK(allocate(device, &buffer_info, NULL, &t.memory));
    INJECT(4);
    CHECK(bind_buffer(device, *r->staging, t.memory, 0));
    INJECT(5);
    void *mapped = NULL;
    CHECK(map(device, t.memory, 0, VK_WHOLE_SIZE, 0, &mapped));
    t.mapped = mapped;
    if (!t.mapped) {status = EVNC_VK_DRIVER_FAILURE; goto cleanup;}
    INJECT(6);
    const VkCommandPoolCreateInfo pool_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_TRANSIENT_BIT,
        .queueFamilyIndex = report->queue_family
    };
    CHECK(create_pool(device, &pool_info, NULL, &t.pool));
    INJECT(7);
    const VkCommandBufferAllocateInfo commands_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = t.pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1
    };
    CHECK(allocate_commands(device, &commands_info, &t.cmd));
    const VkFenceCreateInfo fence_info = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    CHECK(create_fence(device, &fence_info, NULL, &t.fence));
    INJECT(8);

    const struct region full = {0, 0, r->width, r->height};
    const struct region changed = {r->width / 3, r->height / 3,
        r->width - r->width / 3, r->height / 3 + 1};
    status = copy_region(&t, full, true, false, changed, request->fail_after, result);
    if (status != EVNC_VK_OK) goto cleanup;
    status = copy_region(&t, full, false, false, changed, 0, result);
    if (status != EVNC_VK_OK) goto cleanup;
    status = copy_region(&t, changed, true, true, changed, 0, result);
    if (status != EVNC_VK_OK) goto cleanup;
    /* Verify every pixel, including all untouched areas and odd/clipped edges. */
    status = copy_region(&t, full, false, true, changed, 0, result);
    if (status == EVNC_VK_OK && request->draw) {
        status = request->draw(r, t.memory, t.mapped, t.layout, request->draw_context, result);
    }

cleanup:
    /* Every successful submit has completed or the device is lost; ambiguous
     * waits fail-stop the diagnostic. Bound objects precede memory frees. */
    if (t.fence != VK_NULL_HANDLE) destroy_fence(device, t.fence, NULL);
    if (t.pool != VK_NULL_HANDLE) destroy_pool(device, t.pool, NULL);
    if (t.mapped) unmap(device, t.memory);
    destroy_buffer(device, *r->staging, NULL); *r->staging = VK_NULL_HANDLE;
    destroy_image(device, *r->image, NULL); *r->image = VK_NULL_HANDLE;
    if (t.memory != VK_NULL_HANDLE) free_memory(device, t.memory, NULL);
    if (image_memory != VK_NULL_HANDLE) free_memory(device, image_memory, NULL);
    return status;
#undef INJECT
#undef CHECK
}

int32_t evnc_vk_verify_texture(uint32_t width, uint32_t height,
        uint64_t staging_bytes, uint32_t fail_after,
        evnc_vk_admit admit, void *context, int32_t *vk_result) {
    if (!vk_result) return EVNC_VK_INVALID_ARGUMENT;
    *vk_result = VK_SUCCESS;
    if (!admit || !context || fail_after > 9) return EVNC_VK_INVALID_ARGUMENT;
    struct verify_request request = {.admit = admit, .context = context, .fail_after = fail_after};
    struct evnc_vk_report report;
    enum evnc_vk_status status = evnc_vk_with_resources(width, height, staging_bytes,
        &report, verify_resources, &request);
    *vk_result = report.vk_result;
    return (int32_t)status;
}

int32_t evnc_vk_verify_surface(uint32_t width, uint32_t height, uint64_t staging,
        evnc_vk_admit admit, void *context, const struct evnc_vk_surface_request *surface,
        evnc_vk_verify_draw draw, void *draw_context, int32_t *vk_result) {
    if (!vk_result) return EVNC_VK_INVALID_ARGUMENT;
    *vk_result = VK_SUCCESS;
    if (!admit || !context || !surface || !draw || !draw_context)
        return EVNC_VK_INVALID_ARGUMENT;
    struct verify_request request = {
        .admit = admit, .context = context, .draw = draw, .draw_context = draw_context
    };
    return evnc_vk_with_surface_resources(width, height, staging, surface,
        verify_resources, &request, vk_result);
}
