/* SPDX-License-Identifier: MIT
 * A1c2a diagnostic: sample the admitted persistent texture directly into
 * system swapchain images, verify the output through the existing staging.
 * No extra image or allocation, no production entry point.
 */
#include "sample.h"
#include "pattern.h"
#include "desktop_spirv.h"
#include <string.h>

struct sample {
    const struct evnc_vk_resources *r;
    struct evnc_vk_sample_report *report;
    VkDeviceMemory memory;
    uint8_t *mapped;
    VkImageLayout source_layout;
    VkImageView view;
    VkSampler sampler;
    VkDescriptorSetLayout set_layout;
    VkDescriptorPool descriptors;
    VkDescriptorSet set;
    VkPipelineLayout layout;
    VkShaderModule vert, frag;
    VkPipeline pipeline;
    VkFormat format;
    VkExtent2D extent;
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
    PFN_vkCmdCopyImageToBuffer copy;
    PFN_vkInvalidateMappedMemoryRanges invalidate;
};

static enum evnc_vk_status setup(void *opaque, const struct evnc_vk_surface_context *c,
        VkRenderPass pass, VkFormat format, VkExtent2D extent, VkResult *result) {
    struct sample *s = opaque;
    VkDevice device = c->device;
    PFN_vkGetDeviceProcAddr get = c->get_device;
    if (extent.width != s->r->width || extent.height != s->r->height
            || (uint64_t)extent.width * extent.height * 4 > s->r->staging_capacity)
        return EVNC_VK_INVALID_ARGUMENT;
    s->format = format;
    s->extent = extent;
#define LOAD(type, name) PFN_##type name = (PFN_##type)get(device, #type); if (!name) return EVNC_VK_MISSING_ENTRY
#define FIELD(type, field) s->field = (PFN_##type)get(device, #type); if (!s->field) return EVNC_VK_MISSING_ENTRY
    FIELD(vkDestroyImageView, destroy_view);
    FIELD(vkDestroySampler, destroy_sampler);
    FIELD(vkDestroyDescriptorSetLayout, destroy_set_layout);
    FIELD(vkDestroyDescriptorPool, destroy_descriptors);
    FIELD(vkDestroyPipelineLayout, destroy_layout);
    FIELD(vkDestroyShaderModule, destroy_module);
    FIELD(vkDestroyPipeline, destroy_pipeline);
    FIELD(vkCmdPipelineBarrier, barrier);
    FIELD(vkCmdBindPipeline, bind_pipeline);
    FIELD(vkCmdBindDescriptorSets, bind_sets);
    FIELD(vkCmdDraw, draw);
    FIELD(vkCmdCopyImageToBuffer, copy);
    FIELD(vkInvalidateMappedMemoryRanges, invalidate);
    LOAD(vkCreateImageView, create_view);
    LOAD(vkCreateSampler, create_sampler);
    LOAD(vkCreateDescriptorSetLayout, create_set_layout);
    LOAD(vkCreateDescriptorPool, create_descriptors);
    LOAD(vkAllocateDescriptorSets, allocate_set);
    LOAD(vkUpdateDescriptorSets, update_set);
    LOAD(vkCreatePipelineLayout, create_layout);
    LOAD(vkCreateShaderModule, create_module);
    LOAD(vkCreateGraphicsPipelines, create_pipeline);
#undef FIELD
#undef LOAD
#define CHECK(call) do { *result = (call); if (*result != VK_SUCCESS) return EVNC_VK_DRIVER_FAILURE; } while (0)
    const VkImageViewCreateInfo view = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = *s->r->image,
        .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = (VkFormat)s->r->report->format,
        .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}
    };
    CHECK(create_view(device, &view, NULL, &s->view));
    const VkSamplerCreateInfo sampler = {
        .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO,
        .magFilter = VK_FILTER_NEAREST, .minFilter = VK_FILTER_NEAREST,
        .mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST,
        .addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .maxLod = 0.0f
    };
    CHECK(create_sampler(device, &sampler, NULL, &s->sampler));
    const VkDescriptorSetLayoutBinding binding = {
        .binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
        .descriptorCount = 1, .stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT
    };
    const VkDescriptorSetLayoutCreateInfo set_layout = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .bindingCount = 1, .pBindings = &binding
    };
    CHECK(create_set_layout(device, &set_layout, NULL, &s->set_layout));
    const VkDescriptorPoolSize size = {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1};
    const VkDescriptorPoolCreateInfo pool = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
        .maxSets = 1, .poolSizeCount = 1, .pPoolSizes = &size
    };
    CHECK(create_descriptors(device, &pool, NULL, &s->descriptors));
    const VkDescriptorSetAllocateInfo allocation = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool = s->descriptors, .descriptorSetCount = 1, .pSetLayouts = &s->set_layout
    };
    CHECK(allocate_set(device, &allocation, &s->set));
    const VkDescriptorImageInfo info = {
        .sampler = s->sampler, .imageView = s->view,
        .imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
    };
    const VkWriteDescriptorSet write = {
        .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = s->set,
        .dstBinding = 0, .descriptorCount = 1,
        .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, .pImageInfo = &info
    };
    update_set(device, 1, &write, 0, NULL);
    const VkPipelineLayoutCreateInfo layout = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
        .setLayoutCount = 1, .pSetLayouts = &s->set_layout
    };
    CHECK(create_layout(device, &layout, NULL, &s->layout));
    VkShaderModuleCreateInfo module = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(desktop_vert), .pCode = desktop_vert
    };
    CHECK(create_module(device, &module, NULL, &s->vert));
    module.codeSize = sizeof(desktop_frag); module.pCode = desktop_frag;
    CHECK(create_module(device, &module, NULL, &s->frag));
    const VkPipelineShaderStageCreateInfo stages[] = {
        {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_VERTEX_BIT,
         .module = s->vert, .pName = "main"},
        {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_FRAGMENT_BIT,
         .module = s->frag, .pName = "main"}
    };
    const VkPipelineVertexInputStateCreateInfo vertices = {.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
    const VkPipelineInputAssemblyStateCreateInfo assembly = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO, .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST
    };
    const VkViewport viewport = {0, 0, (float)extent.width, (float)extent.height, 0, 1};
    const VkRect2D scissor = {{0, 0}, extent};
    const VkPipelineViewportStateCreateInfo viewports = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,
        .viewportCount = 1, .pViewports = &viewport, .scissorCount = 1, .pScissors = &scissor
    };
    const VkPipelineRasterizationStateCreateInfo raster = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO,
        .polygonMode = VK_POLYGON_MODE_FILL, .cullMode = VK_CULL_MODE_NONE,
        .frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE, .lineWidth = 1
    };
    const VkPipelineMultisampleStateCreateInfo msaa = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO, .rasterizationSamples = VK_SAMPLE_COUNT_1_BIT
    };
    const VkPipelineColorBlendAttachmentState blend = {
        .colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT | VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT
    };
    const VkPipelineColorBlendStateCreateInfo blends = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
        .attachmentCount = 1, .pAttachments = &blend
    };
    const VkGraphicsPipelineCreateInfo pipeline = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .stageCount = 2, .pStages = stages, .pVertexInputState = &vertices,
        .pInputAssemblyState = &assembly, .pViewportState = &viewports,
        .pRasterizationState = &raster, .pMultisampleState = &msaa, .pColorBlendState = &blends,
        .layout = s->layout, .renderPass = pass, .subpass = 0
    };
    CHECK(create_pipeline(device, VK_NULL_HANDLE, 1, &pipeline, NULL, &s->pipeline));
    return EVNC_VK_OK;
#undef CHECK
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
    s->barrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
               0, 0, NULL, 0, NULL, 1, &image);
    s->source_layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
}
static void record(void *opaque, VkCommandBuffer cmd, uint32_t frame) {
    struct sample *s = opaque;
    (void)frame;
    s->bind_pipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, s->pipeline);
    s->bind_sets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, s->layout, 0, 1, &s->set, 0, NULL);
    s->draw(cmd, 3, 1, 0, 0);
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
    s->barrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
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
    VkDevice device = s->r->device;
    if (s->pipeline) s->destroy_pipeline(device, s->pipeline, NULL);
    if (s->frag) s->destroy_module(device, s->frag, NULL);
    if (s->vert) s->destroy_module(device, s->vert, NULL);
    if (s->layout) s->destroy_layout(device, s->layout, NULL);
    if (s->descriptors) s->destroy_descriptors(device, s->descriptors, NULL);
    if (s->set_layout) s->destroy_set_layout(device, s->set_layout, NULL);
    if (s->sampler) s->destroy_sampler(device, s->sampler, NULL);
    if (s->view) s->destroy_view(device, s->view, NULL);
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
