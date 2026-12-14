/* SPDX-License-Identifier: MIT */
#include "desktop_pipeline.h"
#include "desktop_spirv.h"
#include "unified_arena.h"
#include <stdbool.h>
#include <string.h>
static enum evnc_vk_status create(struct evnc_desktop_pipeline *s,
        const struct evnc_vk_surface_context *c, VkImage image, VkFormat source_format,
        VkRenderPass pass, VkExtent2D extent, VkSurfaceTransformFlagBitsKHR transform, VkImageLayout image_layout,
        const struct evnc_uvpp_arena *arena, VkResult *result) {
    s->device = c->device;
    VkDevice device = c->device;
    PFN_vkGetDeviceProcAddr get = c->get_device;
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
    const bool quarter_turn = transform == VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR
                           || transform == VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR;
    const uint32_t width = quarter_turn ? extent.height : extent.width;
    const uint32_t height = quarter_turn ? extent.width : extent.height;
    if (!arena) {
        const VkImageViewCreateInfo view = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = image,
            .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = source_format,
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}
        };
        CHECK(create_view(device, &view, NULL, &s->view));
        VkFilter filter = VK_FILTER_NEAREST;
        if (width != c->width || height != c->height) {
            PFN_vkGetPhysicalDeviceFormatProperties query = (PFN_vkGetPhysicalDeviceFormatProperties)
                c->get_instance(c->instance, "vkGetPhysicalDeviceFormatProperties");
            VkFormatProperties properties = {0};
            if (query) query(c->physical, source_format, &properties);
            if (properties.optimalTilingFeatures & VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT)
                filter = VK_FILTER_LINEAR;
        }
        const VkSamplerCreateInfo sampler = {
            .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO,
            .magFilter = filter, .minFilter = filter,
            .mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST,
            .addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
            .addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
            .addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
            .maxLod = 0.0f
        };
        CHECK(create_sampler(device, &sampler, NULL, &s->sampler));
    }
    const VkDescriptorType type = arena ? VK_DESCRIPTOR_TYPE_STORAGE_BUFFER :
        VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    const uint32_t count = arena ? 2 : 1;
    const VkDescriptorSetLayoutBinding bindings[] = {
        {0, type, 1, VK_SHADER_STAGE_FRAGMENT_BIT, NULL},
        {1, type, 1, VK_SHADER_STAGE_FRAGMENT_BIT, NULL}
    };
    const VkDescriptorSetLayoutCreateInfo set_layout = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .bindingCount = count, .pBindings = bindings
    };
    CHECK(create_set_layout(device, &set_layout, NULL, &s->set_layout));
    const VkDescriptorPoolSize size = {type, count};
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
        .imageLayout = image_layout
    };
    VkDescriptorBufferInfo buffers[2] = {0};
    if (arena) {
        buffers[0] = (VkDescriptorBufferInfo){arena->buffer, 0, arena->pixel_bytes};
        buffers[1] = (VkDescriptorBufferInfo){arena->buffer, arena->pixel_bytes, arena->table_bytes};
    }
    VkWriteDescriptorSet writes[2];
    for (uint32_t i=0; i<count; ++i) {
        writes[i] = (VkWriteDescriptorSet){
            .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = s->set, .dstBinding = i,
            .descriptorCount = 1, .descriptorType = type,
            .pImageInfo = arena ? NULL : &info, .pBufferInfo = arena ? &buffers[i] : NULL
        };
    }
    update_set(device, count, writes, 0, NULL);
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
    module.codeSize = arena ? sizeof(direct_frag) : sizeof(desktop_frag);
    module.pCode = arena ? direct_frag : desktop_frag;
    CHECK(create_module(device, &module, NULL, &s->frag));
    /* Specialized once at owner creation; no per-frame uniform or CPU copy. */
    const uint32_t rotation = (uint32_t)transform;
    const uint32_t parameters[] = {rotation, width, height};
    const VkSpecializationMapEntry entries[] = {
        {0, 0, sizeof(uint32_t)}, {1, 4, sizeof(uint32_t)}, {2, 8, sizeof(uint32_t)}
    };
    const VkSpecializationInfo specialization = {
        .mapEntryCount = 3, .pMapEntries = entries,
        .dataSize = sizeof(parameters), .pData = parameters
    };
    const VkPipelineShaderStageCreateInfo stages[] = {
        {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_VERTEX_BIT,
         .module = s->vert, .pName = "main"},
        {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_FRAGMENT_BIT,
         .module = s->frag, .pName = "main", .pSpecializationInfo = &specialization}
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

enum evnc_vk_status evnc_desktop_pipeline_create(struct evnc_desktop_pipeline *s,
        const struct evnc_vk_surface_context *c, VkImage image, VkFormat format, VkRenderPass pass,
        VkExtent2D extent, VkSurfaceTransformFlagBitsKHR transform, VkImageLayout layout, VkResult *result) {
    return create(s, c, image, format, pass, extent, transform, layout, NULL, result);
}
enum evnc_vk_status evnc_desktop_pipeline_direct(struct evnc_desktop_pipeline *s,
        const struct evnc_vk_surface_context *c, const struct evnc_uvpp_arena *arena,
        VkRenderPass pass, VkExtent2D extent, VkSurfaceTransformFlagBitsKHR transform, VkResult *result) {
    if (!arena || arena->device.surface.device != c->device) return EVNC_VK_INVALID_ARGUMENT;
    return create(s, c, VK_NULL_HANDLE, VK_FORMAT_UNDEFINED, pass, extent, transform,
                  VK_IMAGE_LAYOUT_UNDEFINED, arena, result);
}

void evnc_desktop_pipeline_record(const struct evnc_desktop_pipeline *s, VkCommandBuffer cmd) {
    s->bind_pipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, s->pipeline);
    s->bind_sets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, s->layout, 0, 1, &s->set, 0, NULL);
    s->draw(cmd, 3, 1, 0, 0);
}
void evnc_desktop_pipeline_destroy(struct evnc_desktop_pipeline *s) {
    VkDevice device = s->device;
    if (s->pipeline) s->destroy_pipeline(device, s->pipeline, NULL);
    if (s->frag) s->destroy_module(device, s->frag, NULL);
    if (s->vert) s->destroy_module(device, s->vert, NULL);
    if (s->layout) s->destroy_layout(device, s->layout, NULL);
    if (s->descriptors) s->destroy_descriptors(device, s->descriptors, NULL);
    if (s->set_layout) s->destroy_set_layout(device, s->set_layout, NULL);
    if (s->sampler) s->destroy_sampler(device, s->sampler, NULL);
    if (s->view) s->destroy_view(device, s->view, NULL);
    memset(s, 0, sizeof(*s));
}
