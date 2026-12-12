/* SPDX-License-Identifier: MIT
 * Isolated WSI pixel diagnostics. Shared resource builder, no app caller.
 */
#include "wsi_resources.h"
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#define MAX_FRAMES 32u
#define WAIT_NS 10000000000ull
struct diagnostic { uint32_t frames; struct evnc_vk_wsi_report *report; const struct evnc_vk_wsi_draw *draw; };
static void fail_stop(const char *operation, VkResult result) {
    fprintf(stderr, "WSI diagnostic cannot prove safe retirement: %s result=%d\n", operation, (int)result);
    abort();
}


static enum evnc_vk_status execute(const struct evnc_vk_surface_context *c,
        void *context, VkResult *result) {
    struct diagnostic *request = context;
    struct evnc_vk_wsi_report *report = request->report;
    const struct evnc_vk_wsi_draw *draw = request->draw;
    VkDevice device = c->device;
    struct evnc_wsi_resources r;
    enum evnc_vk_status status = evnc_wsi_resources_create(&r, c, draw != NULL, false, 0, report, result);
    if (status != EVNC_VK_OK) return status;
    if (draw) {
        status = draw->setup(draw->context, c, r.renderpass, r.format, r.extent, result);
        if (status != EVNC_VK_OK) goto cleanup;
    }
    status = EVNC_VK_OK;
    for (uint32_t frame = 0; frame < request->frames; ++frame) {
        uint32_t index = UINT32_MAX;
        *result = r.acquire(device, r.swapchain, WAIT_NS, r.acquired, VK_NULL_HANDLE, &index);
        if (*result != VK_SUCCESS && *result != VK_SUBOPTIMAL_KHR) {
            status = (*result == VK_ERROR_OUT_OF_DATE_KHR || *result == VK_ERROR_SURFACE_LOST_KHR)
                ? EVNC_VK_SURFACE_CHANGED : EVNC_VK_DRIVER_FAILURE;
            goto cleanup;
        }
        const bool suboptimal = *result == VK_SUBOPTIMAL_KHR;
        if (index >= r.count) fail_stop("image index", VK_ERROR_UNKNOWN);
        struct evnc_wsi_slot *s = &r.slots[index];
#define ACTIVE(call) do { *result = (call); if (*result != VK_SUCCESS) fail_stop(#call, *result); } while (0)
        if (s->pending) {
            ACTIVE(r.wait(device, 1, &s->presented, VK_TRUE, WAIT_NS));
            s->pending = false;
            ++report->retired;
            ACTIVE(r.reset_fences(device, 1, &s->presented));
        }
        if (s->seen) ++report->reacquired;
        s->seen = true;
        ACTIVE(r.reset_pool(device, r.pool, 0));
        ACTIVE(r.reset_fences(device, 1, &r.submitted));
        const VkCommandBufferBeginInfo begin_info = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT
        };
        ACTIVE(r.begin(r.command, &begin_info));
        VkClearValue color = {.color = {.float32 = {frame % 2 ? 0.8f : 0.2f, 0.5f, 0.15f, 1.0f}}};
        const VkRenderPassBeginInfo pass = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .renderPass = r.renderpass, .framebuffer = s->framebuffer,
            .renderArea = {{0, 0}, r.extent}, .clearValueCount = 1, .pClearValues = &color
        };
        if (draw) draw->prepare(draw->context, r.command);
        r.begin_pass(r.command, &pass, VK_SUBPASS_CONTENTS_INLINE);
        if (draw) draw->record(draw->context, r.command, frame);
        r.end_pass(r.command);
        if (draw) draw->readback(draw->context, r.command, r.images[index]);
        ACTIVE(r.end(r.command));
        const VkPipelineStageFlags stage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        const VkSubmitInfo submit_info = {
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .waitSemaphoreCount = 1, .pWaitSemaphores = &r.acquired,
            .pWaitDstStageMask = &stage, .commandBufferCount = 1, .pCommandBuffers = &r.command,
            .signalSemaphoreCount = 1, .pSignalSemaphores = &s->rendered
        };
        ACTIVE(r.submit(c->queue, 1, &submit_info, r.submitted));
        const VkSwapchainPresentFenceInfoEXT fence = {
            .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_PRESENT_FENCE_INFO_EXT,
            .swapchainCount = 1, .pFences = &s->presented
        };
        const VkPresentInfoKHR present_info = {
            .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR, .pNext = &fence,
            .waitSemaphoreCount = 1, .pWaitSemaphores = &s->rendered,
            .swapchainCount = 1, .pSwapchains = &r.swapchain, .pImageIndices = &index
        };
        *result = r.present(c->queue, &present_info);
        if (*result != VK_SUCCESS && *result != VK_SUBOPTIMAL_KHR) fail_stop("present", *result);
        const bool changed = suboptimal || *result == VK_SUBOPTIMAL_KHR;
        s->pending = true;
        ++report->presented;
        /* Protect r.command r.pool/acquire semaphore reuse, not WSI completion. */
        ACTIVE(r.wait(device, 1, &r.submitted, VK_TRUE, WAIT_NS));
        if (draw) {
            status = draw->verify(draw->context, result);
            if (status != EVNC_VK_OK) goto cleanup;
        }
        if (changed) { status = EVNC_VK_SURFACE_CHANGED; goto cleanup; }
#undef ACTIVE
    }

cleanup:
    /* No device/queue WaitIdle. Every successful present has its own fence. */
    for (uint32_t i = 0; i < r.count; ++i) {
        struct evnc_wsi_slot *s = &r.slots[i];
        if (s->pending) {
            VkResult retired = r.wait(device, 1, &s->presented, VK_TRUE, WAIT_NS);
            if (retired != VK_SUCCESS) fail_stop("present retirement", retired);
            ++report->retired;
        }
    }

    if (draw) draw->destroy(draw->context);
    evnc_wsi_resources_destroy(&r);
    return status;
}
enum evnc_vk_status evnc_vk_wsi_diagnostic(uint32_t width, uint32_t height,
        uint32_t frames, const char *extension, evnc_vk_create_surface create,
        void *platform, struct evnc_vk_wsi_report *report) {
    if (!report) return EVNC_VK_INVALID_ARGUMENT;
    memset(report, 0, sizeof(*report));
    if (!frames || frames > MAX_FRAMES) return EVNC_VK_INVALID_ARGUMENT;
    struct diagnostic diagnostic = {.frames = frames, .report = report};
    const struct evnc_vk_surface_request request = {
        .extension = extension, .create = create, .platform = platform,
        .action = execute, .context = &diagnostic
    };
    return evnc_vk_with_surface(width, height, &request, &report->vk_result);
}

enum evnc_vk_status evnc_vk_wsi_draw_diagnostic(const struct evnc_vk_surface_context *c,
        uint32_t frames, const struct evnc_vk_wsi_draw *draw, struct evnc_vk_wsi_report *report,
        VkResult *result) {
    if (!c || !draw || !draw->setup || !draw->prepare || !draw->record || !draw->readback || !draw->verify
            || !draw->destroy || !report || !result || !frames || frames > MAX_FRAMES)
        return EVNC_VK_INVALID_ARGUMENT;
    memset(report, 0, sizeof(*report));
    struct diagnostic request = {.frames = frames, .report = report, .draw = draw};
    return execute(c, &request, result);
}
