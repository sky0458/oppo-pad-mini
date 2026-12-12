/* SPDX-License-Identifier: MIT */
#ifndef EVNC_GPU_LEASE_BRIDGE_H
#define EVNC_GPU_LEASE_BRIDGE_H
#include <stddef.h>
#include <stdint.h>
/* Versioned C ABI across CPU and Vulkan shared libraries. Synchronous,
 * tightly packed destination; no native pointer crosses Java or survives. */
typedef int64_t (*evnc_gpu_lease_copy_v1_fn)(uint64_t capture, uint64_t sequence,
    uint32_t x, uint32_t y, uint32_t width, uint32_t height, uint32_t *destination,
    size_t length, uint32_t format);
int64_t evnc_gpu_lease_copy_v1(uint64_t capture, uint64_t sequence,
    uint32_t x, uint32_t y, uint32_t width, uint32_t height, uint32_t *destination,
    size_t length, uint32_t format);
/* Separate versioned plan and acknowledgement exports. */
typedef int64_t (*evnc_gpu_lease_plan_v1_fn)(uint64_t,uint64_t,uint64_t,
    uint32_t,uint32_t,uint32_t,uint32_t,int64_t *);
typedef int64_t (*evnc_gpu_lease_ack_v1_fn)(uint64_t,uint64_t,uint64_t,uint64_t);
int64_t evnc_gpu_lease_plan_v1(uint64_t,uint64_t,uint64_t,
    uint32_t,uint32_t,uint32_t,uint32_t,int64_t *);
int64_t evnc_gpu_lease_ack_v1(uint64_t,uint64_t,uint64_t,uint64_t);
/* V2 sparse batch bridge. Fixed-size descriptors; caller-owned mapped staging.
 * A preview is non-consuming; successful copy advances exactly one batch. */
struct evnc_gpu_chunk_v2 {uint32_t x,y,width,height,offset;};
#define EVNC_GPU_MAX_CHUNKS_V2 32
typedef int64_t (*evnc_gpu_lease_plan_v2_fn)(uint64_t,uint64_t,uint64_t,
    uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,int64_t *,size_t);
typedef int64_t (*evnc_gpu_lease_peek_v2_fn)(uint64_t,uint64_t,uint64_t,uint32_t,
    struct evnc_gpu_chunk_v2 *,size_t,uint32_t *,size_t);
typedef int64_t (*evnc_gpu_lease_copy_v2_fn)(uint64_t,uint64_t,uint64_t,uint32_t,
    const struct evnc_gpu_chunk_v2 *,size_t,uint32_t *,size_t,uint32_t);
typedef int64_t (*evnc_gpu_lease_ack_v2_fn)(uint64_t,uint64_t,uint64_t,uint64_t);
int64_t evnc_gpu_lease_plan_v2(uint64_t,uint64_t,uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,int64_t *,size_t);
int64_t evnc_gpu_lease_peek_v2(uint64_t,uint64_t,uint64_t,uint32_t,struct evnc_gpu_chunk_v2 *,size_t,uint32_t *,size_t);
int64_t evnc_gpu_lease_copy_v2(uint64_t,uint64_t,uint64_t,uint32_t,const struct evnc_gpu_chunk_v2 *,size_t,uint32_t *,size_t,uint32_t);
int64_t evnc_gpu_lease_ack_v2(uint64_t,uint64_t,uint64_t,uint64_t);
#endif
