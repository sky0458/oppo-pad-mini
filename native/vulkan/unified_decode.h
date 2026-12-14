/* SPDX-License-Identifier: MIT */
#ifndef EVNC_UNIFIED_DECODE_H
#define EVNC_UNIFIED_DECODE_H
#include "unified_arena.h"
/* Worker-confined. No CPU/WSI queue concurrency. Submission owns every
 * destination until its fence, even when a surface or packet is cancelled. */
struct evnc_uvpp_decode {
    struct evnc_uvpp_arena *arena;
    VkDescriptorSetLayout set_layout;
    VkDescriptorPool pool;
    VkDescriptorSet set;
    VkPipelineLayout layout;
    VkShaderModule module;
    VkPipeline pipeline;
    VkCommandPool commands;
    VkCommandBuffer cmd;
    VkFence fence;
    uint32_t slots[UVPP_BATCH / 32], count;
    bool pending;
};
VkResult evnc_uvpp_decode_open(struct evnc_uvpp_decode *, struct evnc_uvpp_arena *);
VkResult evnc_uvpp_decode_submit(struct evnc_uvpp_decode *, uint32_t jobs);
VkResult evnc_uvpp_decode_poll(struct evnc_uvpp_decode *, bool cpu_consumer);
VkResult evnc_uvpp_decode_close(struct evnc_uvpp_decode *);
#endif
