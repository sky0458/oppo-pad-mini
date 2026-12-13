/* SPDX-License-Identifier: MIT
 * A1c2a diagnostic: sample the admitted persistent texture directly into
 * system swapchain images, verify the output through the existing staging.
 * No extra image or allocation, no production entry point.
 */
#include "sample.h"
#include "pattern.h"
#include "desktop_pipeline.h"
#include <string.h>

struct sample {
    const struct evnc_vk_resources *r;
    struct evnc_vk_sample_report *report;
    VkDeviceMemory memory;
    uint8_t *mapped;
    VkImageLayout source_layout;
    struct evnc_desktop_pipeline pipeline;
    VkFormat format;
    VkExtent2D extent;
    PFN_vkCmdCopyImageToBuffer copy;
    PFN_vkInvalidateMappedMemoryRanges invalidate;
};

static enum evnc_vk_status setup(void *opaque, const struct evnc_vk_surface_context *c,
        VkRenderPass pass, VkFormat format, VkExtent2D extent, VkResult *result) {
    struct sample *s = opaque;
    if (extent.width != s->r->width || extent.height != s->r->height
            || (uint64_t)extent.width * extent.height * 4 > s->r->staging_capacity)
        return EVNC_VK_INVALID_ARGUMENT;
    s->format = format;
    s->extent = extent;
    s->copy = (PFN_vkCmdCopyImageToBuffer)c->get_device(c->device, "vkCmdCopyImageToBuffer");
    s->invalidate = (PFN_vkInvalidateMappedMemoryRanges)c->get_device(c->device, "vkInvalidateMappedMemoryRanges");
    if (!s->copy || !s->invalidate) return EVNC_VK_MISSING_ENTRY;
    return evnc_desktop_pipeline_create(&s->pipeline, c, *s->r->image,
        (VkFormat)s->r->report->format, pass, extent, VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, result);
}
/* Transition source before entering the render pass, not inside it. */
static void prepare(void *opaque, VkCommandBuffer cmd) {
    struct sample *s = opaque;
    if (s->source_layout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) return;
    const VkImageMemoryBarrier image = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_SHADER_READ_BIT, .oldLayout = s->source_layout,
        .newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = *s->r->image, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}
    };
    s->pipeline.barrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
               0, 0, NULL, 0, NULL, 1, &image);
    s->source_layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
}
static void record(void *opaque, VkCommandBuffer cmd, uint32_t frame) {
    struct sample *s = opaque;
    (void)frame;
    evnc_desktop_pipeline_record(&s->pipeline, cmd);
}
static void readback(void *opaque, VkCommandBuffer cmd, VkImage image) {
    struct sample *s = opaque;
    const VkBufferImageCopy copy = {
        .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .imageExtent = {s->extent.width, s->extent.height, 1}
    };
    s->copy(cmd, image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, *s->r->staging, 1, &copy);
    const VkBufferMemoryBarrier host = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .buffer = *s->r->staging, .offset = 0, .size = (uint64_t)s->extent.width * s->extent.height * 4
    };
    const VkImageMemoryBarrier present = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        .newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = image, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}
    };
    s->pipeline.barrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
               0, 0, NULL, 1, &host, 1, &present);
}
static enum evnc_vk_status verify(void *opaque, VkResult *result) {
    struct sample *s = opaque;
    const VkMappedMemoryRange range = {
        .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = s->memory, .offset = 0, .size = VK_WHOLE_SIZE
    };
    *result = s->invalidate(s->r->device, 1, &range);
    if (*result != VK_SUCCESS) return EVNC_VK_DRIVER_FAILURE;
    uint32_t w = s->extent.width, h = s->extent.height;
    const struct region changed = {w / 3, h / 3, w - w / 3, h / 3 + 1};
    for (uint32_t y = 0; y < h; ++y) for (uint32_t x = 0; x < w; ++x) {
        uint8_t expected[4];
        pixel(x, y, contains(changed, x, y), s->format, expected);
        if (memcmp(s->mapped + ((size_t)y * w + x) * 4, expected, 4) != 0)
            return EVNC_VK_PIXEL_MISMATCH;
    }
    s->report->verified_pixels += (uint64_t)w * h;
    return EVNC_VK_OK;
}
static void destroy(void *opaque) {
    struct sample *s = opaque;
    evnc_desktop_pipeline_destroy(&s->pipeline);
}
enum evnc_vk_status evnc_vk_sample_present(const struct evnc_vk_resources *r,
        VkDeviceMemory memory, uint8_t *mapped, VkImageLayout layout, void *context, VkResult *result) {
    if (!r->surface || layout != VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL || !context)
        return EVNC_VK_INVALID_ARGUMENT;
    struct evnc_vk_sample_report *report = context;
    memset(report, 0, sizeof(*report));
    struct sample sample = {.r = r, .report = report, .memory = memory, .mapped = mapped, .source_layout = layout};
    const struct evnc_vk_wsi_draw draw = {
        .context = &sample, .setup = setup, .prepare = prepare, .record = record,
        .readback = readback, .verify = verify, .destroy = destroy
    };
    return evnc_vk_wsi_draw_diagnostic(r->surface, 8, &draw, &report->wsi, result);
}
