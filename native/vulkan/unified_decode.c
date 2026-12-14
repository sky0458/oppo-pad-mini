/* SPDX-License-Identifier: MIT
 * Fused MVS candidate. The caller supplies a bounded, dependency-free strip
 * of whole exclusive 64x32 destination slots, never committed/read slots.
 * Production requires a device-specific qualification; the oracle exercises
 * the same command and descriptor path without enabling a production route.
 */
#include "unified_decode.h"
#include "mvs_spirv.h"
#include <string.h>

#define GET(fn) ((PFN_##fn)s->get_device(s->device, #fn))
#define CHECK(call) do { VkResult r = (call); if (r != VK_SUCCESS) { \
    if (r == VK_ERROR_DEVICE_LOST) { evnc_uvpp_lost(a); } return r; } } while (0)

VkResult evnc_uvpp_decode_open(struct evnc_uvpp_decode *k, struct evnc_uvpp_arena *a) {
    if (!a || !k || k->arena || atomic_load(&a->lost)) return VK_ERROR_INITIALIZATION_FAILED;
    const struct evnc_vk_surface_context *s = &a->device.surface;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties query = (PFN_vkGetPhysicalDeviceQueueFamilyProperties)
        s->get_instance(s->instance, "vkGetPhysicalDeviceQueueFamilyProperties");
    VkQueueFamilyProperties queues[128];
    uint32_t n = 128;
    if (!query) return VK_ERROR_EXTENSION_NOT_PRESENT;
    query(s->physical, &n, queues);
    if (s->family >= n || !(queues[s->family].queueFlags & VK_QUEUE_COMPUTE_BIT))
        return VK_ERROR_FEATURE_NOT_PRESENT;
    k->arena = a;
    const VkDescriptorSetLayoutBinding bindings[2] = {
        {0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL}};
    const VkDescriptorSetLayoutCreateInfo set = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .bindingCount=2, .pBindings=bindings};
    CHECK(GET(vkCreateDescriptorSetLayout)(s->device, &set, NULL, &k->set_layout));
    const VkDescriptorPoolSize size = {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 2};
    const VkDescriptorPoolCreateInfo pool = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
        .maxSets=1, .poolSizeCount=1, .pPoolSizes=&size};
    CHECK(GET(vkCreateDescriptorPool)(s->device, &pool, NULL, &k->pool));
    const VkDescriptorSetAllocateInfo alloc = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool=k->pool, .descriptorSetCount=1, .pSetLayouts=&k->set_layout};
    CHECK(GET(vkAllocateDescriptorSets)(s->device, &alloc, &k->set));
    const VkDescriptorBufferInfo buffers[2] = {
        {a->buffer,0,a->pixel_bytes}, {a->buffer,a->job_offset,a->job_bytes}};
    VkWriteDescriptorSet writes[2];
    for (uint32_t i=0; i<2; ++i) writes[i]=(VkWriteDescriptorSet){
        .sType=VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet=k->set, .dstBinding=i,
        .descriptorCount=1, .descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo=&buffers[i]};
    GET(vkUpdateDescriptorSets)(s->device,2,writes,0,NULL);
    const VkPipelineLayoutCreateInfo layout = {.sType=VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
        .setLayoutCount=1, .pSetLayouts=&k->set_layout};
    CHECK(GET(vkCreatePipelineLayout)(s->device,&layout,NULL,&k->layout));
    const VkShaderModuleCreateInfo module = {.sType=VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize=sizeof(mvs_comp), .pCode=mvs_comp};
    CHECK(GET(vkCreateShaderModule)(s->device,&module,NULL,&k->module));
    const VkComputePipelineCreateInfo pipe = {.sType=VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
        .layout=k->layout, .stage={.sType=VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
        .stage=VK_SHADER_STAGE_COMPUTE_BIT, .module=k->module, .pName="main"}};
    CHECK(GET(vkCreateComputePipelines)(s->device,VK_NULL_HANDLE,1,&pipe,NULL,&k->pipeline));
    const VkCommandPoolCreateInfo commands = {.sType=VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .queueFamilyIndex=s->family};
    CHECK(GET(vkCreateCommandPool)(s->device,&commands,NULL,&k->commands));
    const VkCommandBufferAllocateInfo cmd = {.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool=k->commands, .level=VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount=1};
    CHECK(GET(vkAllocateCommandBuffers)(s->device,&cmd,&k->cmd));
    const VkFenceCreateInfo fence = {.sType=VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    CHECK(GET(vkCreateFence)(s->device,&fence,NULL,&k->fence));
    return VK_SUCCESS;
}

static bool validate(struct evnc_uvpp_decode *k, uint32_t n) {
    struct evnc_uvpp_arena *a=k->arena;
    if (!n || n>UVPP_BATCH || n%32) return false;
    for (uint32_t i=0; i<n; ++i) {
        uint32_t *job=a->jobs+UVPP_JOB_BASE+i*UVPP_JOB_WORDS;
        uint32_t slot=job[0]/2048, block=i/32;
        if (slot>=a->tiles*UVPP_VERSIONS || job[1]!=64 || job[3]>1 ||
            job[0]%2048!=(i%8)*8+(i%32/8)*512) return false;
        if (i%32==0) {
            for (uint32_t j=0; j<block; ++j) if (k->slots[j]==slot) return false;
            k->slots[block]=slot;
        } else if (slot!=k->slots[block]) return false;
    }
    k->count=n/32;
    return true;
}

VkResult evnc_uvpp_decode_submit(struct evnc_uvpp_decode *k, uint32_t n) {
    if (!k || !k->arena || !k->fence || k->pending || !validate(k,n)) return VK_ERROR_INITIALIZATION_FAILED;
    struct evnc_uvpp_arena *a=k->arena;
    const struct evnc_vk_surface_context *s=&a->device.surface;
    CHECK(evnc_uvpp_cache(a,a->job_offset,(UVPP_JOB_BASE+n*UVPP_JOB_WORDS)*4u,false));
    // Non-coherent atoms can never overlap another slot. Make even initial
    // zeroing available before the shader takes ownership of each destination.
    for (uint32_t i=0; i<k->count; ++i)
        CHECK(evnc_uvpp_cache(a,(uint64_t)k->slots[i]*UVPP_SLOT_BYTES,UVPP_SLOT_BYTES,false));
    CHECK(GET(vkResetCommandPool)(s->device,k->commands,0));
    CHECK(GET(vkResetFences)(s->device,1,&k->fence));
    const VkCommandBufferBeginInfo begin = {.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    CHECK(GET(vkBeginCommandBuffer)(k->cmd,&begin));
    GET(vkCmdBindPipeline)(k->cmd,VK_PIPELINE_BIND_POINT_COMPUTE,k->pipeline);
    GET(vkCmdBindDescriptorSets)(k->cmd,VK_PIPELINE_BIND_POINT_COMPUTE,k->layout,0,1,&k->set,0,NULL);
    GET(vkCmdDispatch)(k->cmd,n,1,1);
    const VkMemoryBarrier barrier = {.sType=VK_STRUCTURE_TYPE_MEMORY_BARRIER,
        .srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT, .dstAccessMask=VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_HOST_READ_BIT};
    GET(vkCmdPipelineBarrier)(k->cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT|VK_PIPELINE_STAGE_HOST_BIT,0,1,&barrier,0,NULL,0,NULL);
    CHECK(GET(vkEndCommandBuffer)(k->cmd));
    const VkSubmitInfo info={.sType=VK_STRUCTURE_TYPE_SUBMIT_INFO,.commandBufferCount=1,.pCommandBuffers=&k->cmd};
    CHECK(GET(vkQueueSubmit)(s->decode_queue ? s->decode_queue : s->queue,1,&info,k->fence));
    k->pending=true;
    return VK_SUCCESS;
}

VkResult evnc_uvpp_decode_poll(struct evnc_uvpp_decode *k, bool cpu_consumer) {
    if (!k || !k->arena || !k->pending) return VK_ERROR_INITIALIZATION_FAILED;
    struct evnc_uvpp_arena *a=k->arena;
    const struct evnc_vk_surface_context *s=&a->device.surface;
    CHECK(GET(vkGetFenceStatus)(s->device,k->fence));
    if (cpu_consumer) {
        for (uint32_t i=0; i<k->count; ++i)
            CHECK(evnc_uvpp_cache(a,(uint64_t)k->slots[i]*UVPP_SLOT_BYTES,UVPP_SLOT_BYTES,true));
    }
    k->pending=false;
    return VK_SUCCESS;
}

VkResult evnc_uvpp_decode_close(struct evnc_uvpp_decode *k) {
    if (!k || !k->arena) return VK_ERROR_INITIALIZATION_FAILED;
    if (k->pending) return VK_NOT_READY;
    const struct evnc_vk_surface_context *s=&k->arena->device.surface;
    if (k->fence) GET(vkDestroyFence)(s->device,k->fence,NULL);
    if (k->commands) GET(vkDestroyCommandPool)(s->device,k->commands,NULL);
    if (k->pipeline) GET(vkDestroyPipeline)(s->device,k->pipeline,NULL);
    if (k->module) GET(vkDestroyShaderModule)(s->device,k->module,NULL);
    if (k->layout) GET(vkDestroyPipelineLayout)(s->device,k->layout,NULL);
    if (k->pool) GET(vkDestroyDescriptorPool)(s->device,k->pool,NULL);
    if (k->set_layout) GET(vkDestroyDescriptorSetLayout)(s->device,k->set_layout,NULL);
    memset(k,0,sizeof(*k));
    return VK_SUCCESS;
}
