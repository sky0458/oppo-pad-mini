/* SPDX-License-Identifier: MIT */
#include "compute_upload.h"
#include "compute_spirv.h"
#include <stddef.h>
#include <string.h>

_Static_assert(sizeof(struct evnc_compute_region) == 24, "shader region stride");
_Static_assert(offsetof(struct evnc_compute_meta, regions) == 32, "shader metadata header");
_Static_assert(sizeof(struct evnc_compute_meta) <= EVNC_COMPUTE_META_BYTES, "bounded metadata tail");

bool evnc_compute_meta_build(uint32_t width, uint32_t height, uint64_t staging_bytes,
        const struct evnc_vk_upload_batch *batch, struct evnc_compute_meta *out) {
    if (!out || !width || !height || (uint64_t)width*height > 16777216ull
            || staging_bytes <= EVNC_COMPUTE_META_BYTES || !evnc_staging_allowed(width, height, true, staging_bytes)
            || staging_bytes % 4 || !batch || !batch->regions || !batch->count
            || batch->count > EVNC_VK_MAX_BATCH_REGIONS || !batch->bytes
            || batch->bytes > staging_bytes-EVNC_COMPUTE_META_BYTES
            || !evnc_vk_tile_grid_valid(batch->grid)) return false;
    struct evnc_compute_meta meta = {.grid=batch->grid};
    uint64_t offset = 0, groups = 0;
    for (uint32_t i = 0; i < batch->count; ++i) {
        const struct evnc_vk_batch_region *r = &batch->regions[i];
        if (!r->width || !r->height || r->x >= width || r->y >= height
                || r->width > width-r->x || r->height > height-r->y
                || r->offset != offset) return false;
        uint64_t row = (uint64_t)r->width*4;
        if (r->height > (batch->bytes-offset)/row) return false;
        for (uint32_t j = 0; j < i; ++j) {
            const struct evnc_vk_batch_region *q = &batch->regions[j];
            if (r->x < q->x+q->width && q->x < r->x+r->width
                    && r->y < q->y+q->height && q->y < r->y+r->height) return false;
        }
        groups += ((uint64_t)r->width+7)/8 * (((uint64_t)r->height+7)/8);
        if (groups > UINT32_MAX) return false;
        meta.regions[i] = (struct evnc_compute_region){
            r->x, r->y, r->width, r->height, (uint32_t)(offset/4), (uint32_t)groups};
        offset += row*r->height;
    }
    if (offset != batch->bytes || !groups) return false;
    // Vulkan 1.1 guarantees at least 65535 groups on each axis and 64 invocations.
    // With <=8 Mi texels in staging, y<=8192 even for the worst thin regions.
    meta.dispatch[0] = groups < 1024 ? (uint32_t)groups : 1024;
    meta.dispatch[1] = (uint32_t)((groups+meta.dispatch[0]-1)/meta.dispatch[0]);
    if (meta.dispatch[1] > 65535) return false;
    meta.dispatch[2] = 1;
    meta.total_groups = (uint32_t)groups;
    meta.region_count = batch->count;
    *out = meta;
    return true;
}

static uint64_t aligned_end(uint64_t used, uint64_t allocation, uint64_t atom) {
    uint64_t rem = used % atom;
    uint64_t pad = rem ? atom - rem : 0;
    return pad > allocation - used ? allocation : used + pad;
}
uint32_t evnc_compute_flush_ranges(uint64_t staging, uint64_t allocation, uint64_t bytes,
        uint64_t atom, VkDeviceMemory memory, VkMappedMemoryRange out[2]) {
    if (!out || !memory || !atom || atom > allocation || staging > allocation
            || staging <= EVNC_COMPUTE_META_BYTES || !bytes || bytes > staging - EVNC_COMPUTE_META_BYTES)
        return 0;
    uint64_t first_end = aligned_end(bytes, allocation, atom);
    uint64_t tail_start = staging - EVNC_COMPUTE_META_BYTES;
    tail_start -= tail_start % atom;
    uint64_t tail_end = aligned_end(staging, allocation, atom);
    out[0] = (VkMappedMemoryRange){.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
        .memory = memory, .offset = 0, .size = first_end == allocation ? VK_WHOLE_SIZE : first_end};
    if (first_end >= tail_start) {
        out[0].size = tail_end == allocation ? VK_WHOLE_SIZE : tail_end;
        return 1;
    }
    out[1] = (VkMappedMemoryRange){.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
        .memory = memory, .offset = tail_start,
        .size = tail_end == allocation ? VK_WHOLE_SIZE : tail_end - tail_start};
    return 2;
}

enum evnc_vk_status evnc_compute_upload_create(struct evnc_compute_upload *c,
        VkDevice device, uint32_t family, PFN_vkGetDeviceProcAddr get, VkImage image, VkBuffer staging,
        uint64_t staging_bytes, VkResult *result) {
    if (!c || !device || !get || !image || !staging || !result
            || staging_bytes <= EVNC_COMPUTE_META_BYTES || (staging_bytes > EVNC_STANDARD_STAGING_BYTES
                && staging_bytes != EVNC_UHD_STAGING_BYTES)
            || staging_bytes % 4) return EVNC_VK_INVALID_ARGUMENT;
    c->device = device;
#define FIELD(type, field) c->field = (PFN_##type)get(device, #type); if (!c->field) return EVNC_VK_MISSING_ENTRY
#define LOAD(type, name) PFN_##type name = (PFN_##type)get(device, #type); if (!name) return EVNC_VK_MISSING_ENTRY
    FIELD(vkDestroyImageView, destroy_view);
    FIELD(vkDestroyDescriptorSetLayout, destroy_set_layout);
    FIELD(vkDestroyDescriptorPool, destroy_descriptors);
    FIELD(vkDestroyPipelineLayout, destroy_layout);
    FIELD(vkDestroyShaderModule, destroy_shader);
    FIELD(vkDestroyPipeline, destroy_pipeline);
    FIELD(vkDestroyCommandPool, destroy_pool);
    LOAD(vkCreateImageView, create_view);
    LOAD(vkCreateDescriptorSetLayout, create_set_layout);
    LOAD(vkCreateDescriptorPool, create_descriptors);
    LOAD(vkAllocateDescriptorSets, allocate_set);
    LOAD(vkUpdateDescriptorSets, update_sets);
    LOAD(vkCreatePipelineLayout, create_layout);
    LOAD(vkCreateShaderModule, create_shader);
    LOAD(vkCreateComputePipelines, create_pipeline);
    LOAD(vkCreateCommandPool, create_pool);
    LOAD(vkAllocateCommandBuffers, allocate_commands);
    LOAD(vkBeginCommandBuffer, begin);
    LOAD(vkEndCommandBuffer, end);
    LOAD(vkCmdPipelineBarrier, barrier);
    LOAD(vkCmdBindPipeline, bind);
    LOAD(vkCmdBindDescriptorSets, bind_sets);
    LOAD(vkCmdDispatchIndirect, dispatch);
#undef FIELD
#undef LOAD
#define CHECK(call) do { *result=(call); if (*result!=VK_SUCCESS) return EVNC_VK_DRIVER_FAILURE; } while(0)
    const VkImageViewCreateInfo view = {.sType=VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image=image,.viewType=VK_IMAGE_VIEW_TYPE_2D,.format=VK_FORMAT_R8G8B8A8_UNORM,
        .subresourceRange={VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1}};
    CHECK(create_view(device,&view,NULL,&c->view));
    const VkDescriptorSetLayoutBinding bindings[] = {
        {.binding=0,.descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,.descriptorCount=1,.stageFlags=VK_SHADER_STAGE_COMPUTE_BIT},
        {.binding=1,.descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,.descriptorCount=1,.stageFlags=VK_SHADER_STAGE_COMPUTE_BIT}};
    const VkDescriptorSetLayoutCreateInfo set_info = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .bindingCount=2,.pBindings=bindings};
    CHECK(create_set_layout(device,&set_info,NULL,&c->set_layout));
    const VkDescriptorPoolSize sizes[] = {{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,1},{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,1}};
    const VkDescriptorPoolCreateInfo pool_info = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
        .maxSets=1,.poolSizeCount=2,.pPoolSizes=sizes};
    CHECK(create_descriptors(device,&pool_info,NULL,&c->descriptors));
    const VkDescriptorSetAllocateInfo set_alloc = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool=c->descriptors,.descriptorSetCount=1,.pSetLayouts=&c->set_layout};
    VkDescriptorSet set = VK_NULL_HANDLE;
    CHECK(allocate_set(device,&set_alloc,&set));
    const VkDescriptorBufferInfo buffer_info = {.buffer=staging,.offset=0,.range=staging_bytes};
    const VkDescriptorImageInfo image_info = {.imageView=c->view,.imageLayout=VK_IMAGE_LAYOUT_GENERAL};
    const VkWriteDescriptorSet writes[] = {
        {.sType=VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,.dstSet=set,.dstBinding=0,.descriptorCount=1,
         .descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,.pBufferInfo=&buffer_info},
        {.sType=VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,.dstSet=set,.dstBinding=1,.descriptorCount=1,
         .descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,.pImageInfo=&image_info}};
    update_sets(device,2,writes,0,NULL);
    const VkPipelineLayoutCreateInfo layout = {.sType=VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
        .setLayoutCount=1,.pSetLayouts=&c->set_layout};
    CHECK(create_layout(device,&layout,NULL,&c->layout));
    const VkShaderModuleCreateInfo shader = {.sType=VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize=sizeof(upload_comp),.pCode=upload_comp};
    CHECK(create_shader(device,&shader,NULL,&c->shader));
    const uint32_t meta_word = (uint32_t)((staging_bytes-EVNC_COMPUTE_META_BYTES)/4);
    const VkSpecializationMapEntry entry = {.constantID=0,.offset=0,.size=sizeof(meta_word)};
    const VkSpecializationInfo specialization = {.mapEntryCount=1,.pMapEntries=&entry,
        .dataSize=sizeof(meta_word),.pData=&meta_word};
    const VkComputePipelineCreateInfo pipeline = {.sType=VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
        .stage={.sType=VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,.stage=VK_SHADER_STAGE_COMPUTE_BIT,
        .module=c->shader,.pName="main",.pSpecializationInfo=&specialization},.layout=c->layout};
    CHECK(create_pipeline(device,VK_NULL_HANDLE,1,&pipeline,NULL,&c->pipeline));
    const VkCommandPoolCreateInfo commands_pool = {.sType=VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,.queueFamilyIndex=family};
    CHECK(create_pool(device,&commands_pool,NULL,&c->pool));
    const VkCommandBufferAllocateInfo allocation = {.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool=c->pool,.level=VK_COMMAND_BUFFER_LEVEL_PRIMARY,.commandBufferCount=2};
    CHECK(allocate_commands(device,&allocation,c->commands));
    const VkCommandBufferBeginInfo begin_info = {.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    const VkPipelineStageFlags prior = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT;
    const VkBufferMemoryBarrier host = {.sType=VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
        .srcAccessMask=VK_ACCESS_HOST_WRITE_BIT,.dstAccessMask=VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
        .srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED,.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED,
        .buffer=staging,.offset=0,.size=staging_bytes};
    for (unsigned i=0;i<2;++i) {
        VkCommandBuffer cmd=c->commands[i];
        CHECK(begin(cmd,&begin_info));
        barrier(cmd,VK_PIPELINE_STAGE_HOST_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
            0,0,NULL,1,&host,0,NULL);
        const VkImageMemoryBarrier before = {.sType=VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .srcAccessMask=i ? VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_READ_BIT|VK_ACCESS_TRANSFER_WRITE_BIT : 0,
            .dstAccessMask=VK_ACCESS_SHADER_WRITE_BIT,.oldLayout=i?VK_IMAGE_LAYOUT_GENERAL:VK_IMAGE_LAYOUT_UNDEFINED,
            .newLayout=VK_IMAGE_LAYOUT_GENERAL,.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED,.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED,
            .image=image,.subresourceRange={VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1}};
        barrier(cmd,i?prior:VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            0,0,NULL,0,NULL,1,&before);
        bind(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,c->pipeline);
        bind_sets(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,c->layout,0,1,&set,0,NULL);
        dispatch(cmd,staging,staging_bytes-EVNC_COMPUTE_META_BYTES);
        const VkImageMemoryBarrier after = {.sType=VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT,.dstAccessMask=VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_TRANSFER_READ_BIT,
            .oldLayout=VK_IMAGE_LAYOUT_GENERAL,.newLayout=VK_IMAGE_LAYOUT_GENERAL,
            .srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED,.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED,
            .image=image,.subresourceRange={VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1}};
        barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
            0,0,NULL,0,NULL,1,&after);
        CHECK(end(cmd));
    }
    return EVNC_VK_OK;
#undef CHECK
}

void evnc_compute_upload_destroy(struct evnc_compute_upload *c) {
    if (c->pool) c->destroy_pool(c->device,c->pool,NULL);
    if (c->pipeline) c->destroy_pipeline(c->device,c->pipeline,NULL);
    if (c->shader) c->destroy_shader(c->device,c->shader,NULL);
    if (c->layout) c->destroy_layout(c->device,c->layout,NULL);
    if (c->descriptors) c->destroy_descriptors(c->device,c->descriptors,NULL);
    if (c->set_layout) c->destroy_set_layout(c->device,c->set_layout,NULL);
    if (c->view) c->destroy_view(c->device,c->view,NULL);
    memset(c,0,sizeof(*c));
}
