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
/* V4 sparse batch bridge. Plan binds the crop grid, encoding and source damage; fixed-size
 * descriptors and exact caller-owned mapped bytes. A preview is non-consuming.
 * Layout 0 selects linear Transfer, 1 tiled BGRA Compute. Copy encoding:
 * 0 linear BGRA, 1 linear RGBA, 2 tiled BGRA. No mixed-layout capture. */
struct evnc_gpu_chunk_v4 {uint32_t x,y,width,height,offset;};
#define EVNC_GPU_MAX_CHUNKS_V4 32
#define EVNC_GPU_PLAN_FIELDS_V4 9
typedef int64_t (*evnc_gpu_lease_plan_v4_fn)(uint64_t,uint64_t,uint64_t,
    uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,int64_t *,size_t);
typedef int64_t (*evnc_gpu_lease_peek_v4_fn)(uint64_t,uint64_t,uint64_t,uint32_t,
    struct evnc_gpu_chunk_v4 *,size_t,uint32_t *,size_t);
typedef int64_t (*evnc_gpu_lease_copy_v4_fn)(uint64_t,uint64_t,uint64_t,uint32_t,
    const struct evnc_gpu_chunk_v4 *,size_t,uint32_t *,size_t,uint32_t);
typedef int64_t (*evnc_gpu_lease_ack_v4_fn)(uint64_t,uint64_t,uint64_t,uint64_t);
int64_t evnc_gpu_lease_plan_v4(uint64_t,uint64_t,uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,int64_t *,size_t);
int64_t evnc_gpu_lease_peek_v4(uint64_t,uint64_t,uint64_t,uint32_t,struct evnc_gpu_chunk_v4 *,size_t,uint32_t *,size_t);
int64_t evnc_gpu_lease_copy_v4(uint64_t,uint64_t,uint64_t,uint32_t,const struct evnc_gpu_chunk_v4 *,size_t,uint32_t *,size_t,uint32_t);
int64_t evnc_gpu_lease_ack_v4(uint64_t,uint64_t,uint64_t,uint64_t);
#endif
