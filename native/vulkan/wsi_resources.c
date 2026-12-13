/* SPDX-License-Identifier: MIT */
#include "wsi_resources.h"
#include <string.h>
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

void evnc_wsi_resources_destroy(struct evnc_wsi_resources *r) {
    VkDevice device = r->device;
    if (r->pool) r->destroy_pool(device, r->pool, NULL);
    for (uint32_t i = 0; i < r->count; ++i) {
        struct evnc_wsi_slot *s = &r->slots[i];
        if (s->presented) r->destroy_fence(device, s->presented, NULL);
        if (s->rendered) r->destroy_semaphore(device, s->rendered, NULL);
        if (s->framebuffer) r->destroy_framebuffer(device, s->framebuffer, NULL);
        if (s->view) r->destroy_view(device, s->view, NULL);
    }
    if (r->submitted) r->destroy_fence(device, r->submitted, NULL);
    if (r->acquired) r->destroy_semaphore(device, r->acquired, NULL);
    if (r->renderpass) r->destroy_renderpass(device, r->renderpass, NULL);
    if (r->swapchain) r->destroy_swapchain(device, r->swapchain, NULL);
    memset(r, 0, sizeof(*r));
}
enum evnc_vk_status evnc_wsi_resources_create(struct evnc_wsi_resources *r,
        const struct evnc_vk_surface_context *c, bool readback, bool textured,
        VkSurfaceTransformFlagBitsKHR test_transform, struct evnc_vk_wsi_report *report, VkResult *result) {
    memset(r, 0, sizeof(*r));
    r->device = c->device;
    VkDevice device = c->device;
    enum evnc_vk_status status = EVNC_VK_MISSING_ENTRY;
#define D(type, name) r->name = (PFN_##type)c->get_device(device, #type); if (!r->name) return status
#define I(type, name) r->name = (PFN_##type)c->get_instance(c->instance, #type); if (!r->name) return status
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
    D(vkGetFenceStatus, fence_status);
#undef D
#undef I
    r->release_images = (PFN_vkReleaseSwapchainImagesEXT)c->get_device(device, "vkReleaseSwapchainImagesKHR");
    if (!r->release_images)
        r->release_images = (PFN_vkReleaseSwapchainImagesEXT)c->get_device(device, "vkReleaseSwapchainImagesEXT");
#define CHECK(call) do { *result = (call); if (*result != VK_SUCCESS) {status = EVNC_VK_DRIVER_FAILURE; goto cleanup;} } while (0)
    VkSurfaceCapabilitiesKHR caps;
    CHECK(r->capabilities(c->physical, c->surface, &caps));
    VkImageUsageFlags usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | (readback ? VK_IMAGE_USAGE_TRANSFER_SRC_BIT : 0);
    if ((caps.supportedUsageFlags & usage) != usage
            || !caps.minImageCount || caps.minImageCount > EVNC_WSI_MAX_IMAGES || !caps.maxImageArrayLayers)
        {status = EVNC_VK_SURFACE_UNSUPPORTED; goto cleanup;}
    /* Texture coordinates are logical window coordinates. Pre-rotated
     * swapchain images are in the display's natural orientation. */
    VkSurfaceTransformFlagBitsKHR pre_transform = caps.currentTransform;
    VkSurfaceTransformFlagBitsKHR texture_transform = textured ? pre_transform : VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
#ifdef EVNC_LIVE_TEST
    /* XCB exercises the shader and rotated extent, not Android composition. */
    if (test_transform) texture_transform = test_transform;
#else
    if (test_transform) {status = EVNC_VK_INVALID_ARGUMENT; goto cleanup;}
#endif
    bool quarter_turn = texture_transform == VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR
                     || texture_transform == VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR;
    if (!quarter_turn && texture_transform != VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR
            && texture_transform != VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR)
        {status = EVNC_VK_SURFACE_UNSUPPORTED; goto cleanup;}
    if (!(caps.supportedTransforms & pre_transform))
        {status = EVNC_VK_SURFACE_UNSUPPORTED; goto cleanup;}
    VkExtent2D extent = quarter_turn ? (VkExtent2D){c->height, c->width}
                                    : (VkExtent2D){c->width, c->height};
    VkExtent2D window_extent = test_transform ? extent : (VkExtent2D){c->width, c->height};
    if (!extent.width || !extent.height
            || (caps.currentExtent.width != UINT32_MAX
                && (caps.currentExtent.width != window_extent.width || caps.currentExtent.height != window_extent.height))
            || extent.width < caps.minImageExtent.width || extent.height < caps.minImageExtent.height
            || extent.width > caps.maxImageExtent.width || extent.height > caps.maxImageExtent.height)
        {status = EVNC_VK_SURFACE_CHANGED; goto cleanup;}
    VkCompositeAlphaFlagBitsKHR alpha = choose_alpha(caps.supportedCompositeAlpha);
    if (!alpha) {status = EVNC_VK_SURFACE_UNSUPPORTED; goto cleanup;}
    VkSurfaceFormatKHR supported[128u], selected;
    uint32_t format_count = 128u;
    CHECK(r->formats(c->physical, c->surface, &format_count, supported));
    if (!choose_format(supported, format_count, &selected)) {status = EVNC_VK_SURFACE_UNSUPPORTED; goto cleanup;}
    uint32_t requested = caps.minImageCount < 3 ? caps.minImageCount + 1 : caps.minImageCount;
    if (caps.maxImageCount && requested > caps.maxImageCount) requested = caps.maxImageCount;
    if (requested < caps.minImageCount || requested > EVNC_WSI_MAX_IMAGES) {status = EVNC_VK_SURFACE_UNSUPPORTED; goto cleanup;}
    const VkSwapchainCreateInfoKHR swap_info = {
        .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
        .surface = c->surface, .minImageCount = requested,
        .imageFormat = selected.format, .imageColorSpace = selected.colorSpace,
        .imageExtent = extent, .imageArrayLayers = 1,
        .imageUsage = usage,
        .imageSharingMode = VK_SHARING_MODE_EXCLUSIVE,
        .preTransform = pre_transform, .compositeAlpha = alpha,
        .presentMode = VK_PRESENT_MODE_FIFO_KHR, .clipped = VK_TRUE
    };
    CHECK(r->create_swapchain(device, &swap_info, NULL, &r->swapchain));
    uint32_t actual = EVNC_WSI_MAX_IMAGES;
    CHECK(r->get_images(device, r->swapchain, &actual, r->images));
    if (!actual || actual > EVNC_WSI_MAX_IMAGES) { status = EVNC_VK_SURFACE_UNSUPPORTED; goto cleanup; }
    r->count = actual;
    report->width = extent.width; report->height = extent.height;
    report->image_count = r->count; report->format = selected.format;
    report->present_mode = VK_PRESENT_MODE_FIFO_KHR;
    report->transform = caps.currentTransform; report->alpha = alpha;
    report->logical_swapchain_bytes = (uint64_t)extent.width * extent.height * 4 * r->count;

    const VkAttachmentDescription attachment = {
        .format = selected.format, .samples = VK_SAMPLE_COUNT_1_BIT,
        .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR, .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
        .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE, .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .finalLayout = readback ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : VK_IMAGE_LAYOUT_PRESENT_SRC_KHR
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
        .dependencyCount = readback ? 2u : 1u, .pDependencies = dependencies
    };
    CHECK(r->create_renderpass(device, &render_info, NULL, &r->renderpass));
    const VkSemaphoreCreateInfo sem_info = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    const VkFenceCreateInfo fence_info = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    CHECK(r->create_semaphore(device, &sem_info, NULL, &r->acquired));
    CHECK(r->create_fence(device, &fence_info, NULL, &r->submitted));
    for (uint32_t i = 0; i < r->count; ++i) {
        struct evnc_wsi_slot *s = &r->slots[i];
        const VkImageViewCreateInfo view_info = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = r->images[i],
            .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = selected.format,
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}
        };
        CHECK(r->create_view(device, &view_info, NULL, &s->view));
        const VkFramebufferCreateInfo frame_info = {
            .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .renderPass = r->renderpass,
            .attachmentCount = 1, .pAttachments = &s->view,
            .width = extent.width, .height = extent.height, .layers = 1
        };
        CHECK(r->create_framebuffer(device, &frame_info, NULL, &s->framebuffer));
        CHECK(r->create_semaphore(device, &sem_info, NULL, &s->rendered));
        CHECK(r->create_fence(device, &fence_info, NULL, &s->presented));
    }
    const VkCommandPoolCreateInfo pool_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_TRANSIENT_BIT, .queueFamilyIndex = c->family
    };
    CHECK(r->create_pool(device, &pool_info, NULL, &r->pool));
    const VkCommandBufferAllocateInfo cmd_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = r->pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1
    };
    CHECK(r->allocate_command(device, &cmd_info, &r->command));

    r->extent = extent;
    r->surface_extent = caps.currentExtent;
    r->current_transform = caps.currentTransform;
    r->pre_transform = pre_transform;
    r->texture_transform = texture_transform;
    r->format = selected.format;
    return EVNC_VK_OK;
cleanup:
    evnc_wsi_resources_destroy(r);
    return status;
#undef CHECK
}
