/* SPDX-License-Identifier: MIT
 * A1c1: WSI diagnostic, no desktop texture or application caller.
 */
#include "wsi.h"
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>

#define MAX_IMAGES 8u
#define MAX_FORMATS 128u
#define MAX_FRAMES 32u
#define WAIT_NS 10000000000ull

struct slot {
    VkImageView view;
    VkFramebuffer framebuffer;
    VkSemaphore rendered;
    VkFence presented;
    bool pending, seen;
};
struct diagnostic { uint32_t frames; struct evnc_vk_wsi_report *report; const struct evnc_vk_wsi_draw *draw; };

static VkCompositeAlphaFlagBitsKHR choose_alpha(VkCompositeAlphaFlagsKHR flags) {
    const VkCompositeAlphaFlagBitsKHR choices[] = {
        VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR, VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
        VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR, VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR
    };
    for (size_t i = 0; i < sizeof(choices) / sizeof(choices[0]); ++i)
        if (flags & choices[i]) return choices[i];
    return 0;
}
static bool choose_format(const VkSurfaceFormatKHR *formats, uint32_t count,
        VkSurfaceFormatKHR *selected) {
    const VkFormat order[] = {VK_FORMAT_B8G8R8A8_UNORM, VK_FORMAT_R8G8B8A8_UNORM};
    if (count == 1 && formats[0].format == VK_FORMAT_UNDEFINED
            && formats[0].colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
        *selected = (VkSurfaceFormatKHR){order[0], formats[0].colorSpace}; return true;
    }
    for (size_t f = 0; f < sizeof(order) / sizeof(order[0]); ++f)
        for (uint32_t i = 0; i < count; ++i)
            if (formats[i].format == order[f] && formats[i].colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
                *selected = formats[i]; return true;
            }
    return false;
}
static void fail_stop(const char *operation, VkResult result) {
    fprintf(stderr, "WSI diagnostic cannot prove safe retirement: %s result=%d\n", operation, (int)result);
    abort();
}

static enum evnc_vk_status execute(const struct evnc_vk_surface_context *c,
        void *context, VkResult *result) {
    struct diagnostic *request = context;
    struct evnc_vk_wsi_report *report = request->report;
    VkDevice device = c->device;
    PFN_vkGetDeviceProcAddr get = c->get_device;
    PFN_vkGetInstanceProcAddr instance = c->get_instance;
    enum evnc_vk_status status = EVNC_VK_MISSING_ENTRY;
    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    VkRenderPass renderpass = VK_NULL_HANDLE;
    VkCommandPool pool = VK_NULL_HANDLE;
    VkCommandBuffer command = VK_NULL_HANDLE;
    VkFence submitted = VK_NULL_HANDLE;
    VkSemaphore acquired = VK_NULL_HANDLE;
    struct slot slots[MAX_IMAGES] = {0};
    uint32_t count = 0;
    const struct evnc_vk_wsi_draw *draw = request->draw;
    bool draw_started = false;

#define D(type, name) PFN_##type name = (PFN_##type)get(device, #type); if (!name) return status
#define I(type, name) PFN_##type name = (PFN_##type)instance(c->instance, #type); if (!name) return status
    I(vkGetPhysicalDeviceSurfaceCapabilitiesKHR, capabilities);
    I(vkGetPhysicalDeviceSurfaceFormatsKHR, formats);
    D(vkCreateSwapchainKHR, create_swapchain);
    D(vkDestroySwapchainKHR, destroy_swapchain);
    D(vkGetSwapchainImagesKHR, get_images);
    D(vkCreateImageView, create_view);
    D(vkDestroyImageView, destroy_view);
    D(vkCreateRenderPass, create_renderpass);
    D(vkDestroyRenderPass, destroy_renderpass);
    D(vkCreateFramebuffer, create_framebuffer);
    D(vkDestroyFramebuffer, destroy_framebuffer);
    D(vkCreateCommandPool, create_pool);
    D(vkDestroyCommandPool, destroy_pool);
    D(vkAllocateCommandBuffers, allocate_command);
    D(vkResetCommandPool, reset_pool);
    D(vkBeginCommandBuffer, begin);
    D(vkEndCommandBuffer, end);
    D(vkCmdBeginRenderPass, begin_pass);
    D(vkCmdEndRenderPass, end_pass);
    D(vkCreateSemaphore, create_semaphore);
    D(vkDestroySemaphore, destroy_semaphore);
    D(vkCreateFence, create_fence);
    D(vkDestroyFence, destroy_fence);
    D(vkResetFences, reset_fences);
    D(vkWaitForFences, wait);
    D(vkAcquireNextImageKHR, acquire);
    D(vkQueueSubmit, submit);
    D(vkQueuePresentKHR, present);
#undef D
#undef I
#define CHECK(call) do { *result = (call); if (*result != VK_SUCCESS) {status = EVNC_VK_DRIVER_FAILURE; goto cleanup;} } while (0)
    VkSurfaceCapabilitiesKHR caps;
    CHECK(capabilities(c->physical, c->surface, &caps));
    VkImageUsageFlags usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | (draw ? VK_IMAGE_USAGE_TRANSFER_SRC_BIT : 0);
    if ((caps.supportedUsageFlags & usage) != usage
            || !caps.minImageCount || caps.minImageCount > MAX_IMAGES || !caps.maxImageArrayLayers)
        return EVNC_VK_SURFACE_UNSUPPORTED;
    VkExtent2D extent = caps.currentExtent;
    if (extent.width == UINT32_MAX) extent = (VkExtent2D){c->width, c->height};
    if (!extent.width || !extent.height || extent.width != c->width || extent.height != c->height
            || extent.width < caps.minImageExtent.width || extent.height < caps.minImageExtent.height
            || extent.width > caps.maxImageExtent.width || extent.height > caps.maxImageExtent.height)
        return EVNC_VK_SURFACE_CHANGED;
    VkCompositeAlphaFlagBitsKHR alpha = choose_alpha(caps.supportedCompositeAlpha);
    if (!alpha) return EVNC_VK_SURFACE_UNSUPPORTED;
    VkSurfaceFormatKHR supported[MAX_FORMATS], selected;
    uint32_t format_count = MAX_FORMATS;
    CHECK(formats(c->physical, c->surface, &format_count, supported));
    if (!choose_format(supported, format_count, &selected)) return EVNC_VK_SURFACE_UNSUPPORTED;
    uint32_t requested = caps.minImageCount < 3 ? caps.minImageCount + 1 : caps.minImageCount;
    if (caps.maxImageCount && requested > caps.maxImageCount) requested = caps.maxImageCount;
    if (requested < caps.minImageCount || requested > MAX_IMAGES) return EVNC_VK_SURFACE_UNSUPPORTED;
    const VkSwapchainCreateInfoKHR swap_info = {
        .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
        .surface = c->surface, .minImageCount = requested,
        .imageFormat = selected.format, .imageColorSpace = selected.colorSpace,
        .imageExtent = extent, .imageArrayLayers = 1,
        .imageUsage = usage,
        .imageSharingMode = VK_SHARING_MODE_EXCLUSIVE,
        .preTransform = caps.currentTransform, .compositeAlpha = alpha,
        .presentMode = VK_PRESENT_MODE_FIFO_KHR, .clipped = VK_TRUE
    };
    CHECK(create_swapchain(device, &swap_info, NULL, &swapchain));
    VkImage images[MAX_IMAGES];
    uint32_t actual = MAX_IMAGES;
    CHECK(get_images(device, swapchain, &actual, images));
    if (!actual || actual > MAX_IMAGES) { status = EVNC_VK_SURFACE_UNSUPPORTED; goto cleanup; }
    count = actual;
    report->width = extent.width; report->height = extent.height;
    report->image_count = count; report->format = selected.format;
    report->present_mode = VK_PRESENT_MODE_FIFO_KHR;
    report->transform = caps.currentTransform; report->alpha = alpha;
    report->logical_swapchain_bytes = (uint64_t)extent.width * extent.height * 4 * count;

    const VkAttachmentDescription attachment = {
        .format = selected.format, .samples = VK_SAMPLE_COUNT_1_BIT,
        .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR, .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
        .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE, .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .finalLayout = draw ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : VK_IMAGE_LAYOUT_PRESENT_SRC_KHR
    };
    const VkAttachmentReference reference = {0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    const VkSubpassDescription subpass = {
        .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS,
        .colorAttachmentCount = 1, .pColorAttachments = &reference
    };
    const VkSubpassDependency dependencies[] = {
        {.srcSubpass = VK_SUBPASS_EXTERNAL, .dstSubpass = 0,
         .srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
         .dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
         .dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT},
        {.srcSubpass = 0, .dstSubpass = VK_SUBPASS_EXTERNAL,
         .srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
         .dstStageMask = VK_PIPELINE_STAGE_TRANSFER_BIT,
         .srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
         .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT}
    };
    const VkRenderPassCreateInfo render_info = {
        .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
        .attachmentCount = 1, .pAttachments = &attachment,
        .subpassCount = 1, .pSubpasses = &subpass,
        .dependencyCount = draw ? 2u : 1u, .pDependencies = dependencies
    };
    CHECK(create_renderpass(device, &render_info, NULL, &renderpass));
    if (draw) {
        draw_started = true;
        status = draw->setup(draw->context, c, renderpass, selected.format, extent, result);
        if (status != EVNC_VK_OK) goto cleanup;
    }
    const VkSemaphoreCreateInfo sem_info = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    const VkFenceCreateInfo fence_info = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    CHECK(create_semaphore(device, &sem_info, NULL, &acquired));
    CHECK(create_fence(device, &fence_info, NULL, &submitted));
    for (uint32_t i = 0; i < count; ++i) {
        struct slot *s = &slots[i];
        const VkImageViewCreateInfo view_info = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = images[i],
            .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = selected.format,
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}
        };
        CHECK(create_view(device, &view_info, NULL, &s->view));
        const VkFramebufferCreateInfo frame_info = {
            .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .renderPass = renderpass,
            .attachmentCount = 1, .pAttachments = &s->view,
            .width = extent.width, .height = extent.height, .layers = 1
        };
        CHECK(create_framebuffer(device, &frame_info, NULL, &s->framebuffer));
        CHECK(create_semaphore(device, &sem_info, NULL, &s->rendered));
        CHECK(create_fence(device, &fence_info, NULL, &s->presented));
    }
    const VkCommandPoolCreateInfo pool_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_TRANSIENT_BIT, .queueFamilyIndex = c->family
    };
    CHECK(create_pool(device, &pool_info, NULL, &pool));
    const VkCommandBufferAllocateInfo cmd_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1
    };
    CHECK(allocate_command(device, &cmd_info, &command));
    status = EVNC_VK_OK;
    for (uint32_t frame = 0; frame < request->frames; ++frame) {
        uint32_t index = UINT32_MAX;
        *result = acquire(device, swapchain, WAIT_NS, acquired, VK_NULL_HANDLE, &index);
        if (*result != VK_SUCCESS && *result != VK_SUBOPTIMAL_KHR) {
            status = (*result == VK_ERROR_OUT_OF_DATE_KHR || *result == VK_ERROR_SURFACE_LOST_KHR)
                ? EVNC_VK_SURFACE_CHANGED : EVNC_VK_DRIVER_FAILURE;
            goto cleanup;
        }
        const bool suboptimal = *result == VK_SUBOPTIMAL_KHR;
        if (index >= count) fail_stop("image index", VK_ERROR_UNKNOWN);
        struct slot *s = &slots[index];
#define ACTIVE(call) do { *result = (call); if (*result != VK_SUCCESS) fail_stop(#call, *result); } while (0)
        if (s->pending) {
            ACTIVE(wait(device, 1, &s->presented, VK_TRUE, WAIT_NS));
            s->pending = false;
            ++report->retired;
            ACTIVE(reset_fences(device, 1, &s->presented));
        }
        if (s->seen) ++report->reacquired;
        s->seen = true;
        ACTIVE(reset_pool(device, pool, 0));
        ACTIVE(reset_fences(device, 1, &submitted));
        const VkCommandBufferBeginInfo begin_info = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT
        };
        ACTIVE(begin(command, &begin_info));
        VkClearValue color = {.color = {.float32 = {frame % 2 ? 0.8f : 0.2f, 0.5f, 0.15f, 1.0f}}};
        const VkRenderPassBeginInfo pass = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .renderPass = renderpass, .framebuffer = s->framebuffer,
            .renderArea = {{0, 0}, extent}, .clearValueCount = 1, .pClearValues = &color
        };
        if (draw) draw->prepare(draw->context, command);
        begin_pass(command, &pass, VK_SUBPASS_CONTENTS_INLINE);
        if (draw) draw->record(draw->context, command, frame);
        end_pass(command);
        if (draw) draw->readback(draw->context, command, images[index]);
        ACTIVE(end(command));
        const VkPipelineStageFlags stage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        const VkSubmitInfo submit_info = {
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .waitSemaphoreCount = 1, .pWaitSemaphores = &acquired,
            .pWaitDstStageMask = &stage, .commandBufferCount = 1, .pCommandBuffers = &command,
            .signalSemaphoreCount = 1, .pSignalSemaphores = &s->rendered
        };
        ACTIVE(submit(c->queue, 1, &submit_info, submitted));
        const VkSwapchainPresentFenceInfoEXT fence = {
            .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_PRESENT_FENCE_INFO_EXT,
            .swapchainCount = 1, .pFences = &s->presented
        };
        const VkPresentInfoKHR present_info = {
            .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR, .pNext = &fence,
            .waitSemaphoreCount = 1, .pWaitSemaphores = &s->rendered,
            .swapchainCount = 1, .pSwapchains = &swapchain, .pImageIndices = &index
        };
        *result = present(c->queue, &present_info);
        if (*result != VK_SUCCESS && *result != VK_SUBOPTIMAL_KHR) fail_stop("present", *result);
        const bool changed = suboptimal || *result == VK_SUBOPTIMAL_KHR;
        s->pending = true;
        ++report->presented;
        /* Protect command pool/acquire semaphore reuse, not WSI completion. */
        ACTIVE(wait(device, 1, &submitted, VK_TRUE, WAIT_NS));
        if (draw) {
            status = draw->verify(draw->context, result);
            if (status != EVNC_VK_OK) goto cleanup;
        }
        if (changed) { status = EVNC_VK_SURFACE_CHANGED; goto cleanup; }
#undef ACTIVE
    }

cleanup:
    /* No device/queue WaitIdle. Every successful present has its own fence. */
    for (uint32_t i = 0; i < count; ++i) {
        struct slot *s = &slots[i];
        if (s->pending) {
            VkResult retired = wait(device, 1, &s->presented, VK_TRUE, WAIT_NS);
            if (retired != VK_SUCCESS) fail_stop("present retirement", retired);
            ++report->retired;
        }
    }
    if (pool != VK_NULL_HANDLE) destroy_pool(device, pool, NULL);
    for (uint32_t i = 0; i < count; ++i) {
        const struct slot *s = &slots[i];
        if (s->presented != VK_NULL_HANDLE) destroy_fence(device, s->presented, NULL);
        if (s->rendered != VK_NULL_HANDLE) destroy_semaphore(device, s->rendered, NULL);
        if (s->framebuffer != VK_NULL_HANDLE) destroy_framebuffer(device, s->framebuffer, NULL);
        if (s->view != VK_NULL_HANDLE) destroy_view(device, s->view, NULL);
    }
    if (submitted != VK_NULL_HANDLE) destroy_fence(device, submitted, NULL);
    if (acquired != VK_NULL_HANDLE) destroy_semaphore(device, acquired, NULL);
    if (draw_started) draw->destroy(draw->context);
    if (renderpass != VK_NULL_HANDLE) destroy_renderpass(device, renderpass, NULL);
    if (swapchain != VK_NULL_HANDLE) destroy_swapchain(device, swapchain, NULL);
    return status;
#undef CHECK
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
