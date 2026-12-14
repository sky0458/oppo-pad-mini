/* SPDX-License-Identifier: MIT */
#ifndef EVNC_SPARSE_LEASE_H
#define EVNC_SPARSE_LEASE_H
#include <stdbool.h>
#include "live_wsi.h"
#include "../jni/gpu_lease_bridge.h"

/* Worker-confined, one logical Capture, no retained mapping or descriptor pointer.
 * The scheduler still owns evnc_frame_finish. A failure requires retirement. */
struct evnc_sparse_bridge {
    evnc_gpu_lease_plan_v4_fn plan;
    evnc_gpu_lease_peek_v4_fn peek;
    evnc_gpu_lease_copy_v4_fn copy;
    evnc_gpu_lease_ack_v4_fn ack;
};
enum evnc_sparse_phase {
    EVNC_SPARSE_EMPTY, EVNC_SPARSE_PLANNED, EVNC_SPARSE_UPLOADING,
    EVNC_SPARSE_ACK, EVNC_SPARSE_FAILED, EVNC_SPARSE_READY_TO_SUBMIT
};
/* Existing WSI statuses 0..4 are preserved; 5 denotes accepted final upload. */
#define EVNC_SPARSE_FINAL 5
#define EVNC_SPARSE_STAGED 7
/* One bounded preview owned by the current Capture. Retain it across BUSY;
 * no staging mapping or borrowed pointer survives a call. */
struct evnc_sparse_batch_cache {
    struct evnc_gpu_chunk_v4 chunks[EVNC_GPU_MAX_CHUNKS_V4];
    struct evnc_vk_batch_region regions[EVNC_VK_MAX_BATCH_REGIONS];
    uint32_t count, bytes;
    bool final;
};
struct evnc_sparse_lease {
    uint64_t capture, epoch, base, target, remaining;
    uint32_t capacity;
    uint32_t source_bytes, planned_bytes, bounding_bytes, region_count;
    struct evnc_vk_tile_grid grid; /* zero for Transfer, exact Lease grid for Compute */
    int32_t kind;
    enum evnc_sparse_phase phase;
    struct evnc_sparse_batch_cache batch;
};
int evnc_sparse_plan(struct evnc_sparse_lease *, const struct evnc_sparse_bridge *,
    struct evnc_vk_live_wsi *, uint64_t capture, uint64_t epoch, uint32_t capacity,
    uint32_t x, uint32_t y, uint32_t width, uint32_t height, uint32_t cost, int64_t plan[5]);
int evnc_sparse_begin(struct evnc_sparse_lease *, struct evnc_vk_live_wsi *, uint64_t capture);
/* The final staging copy runs before any Surface acquire. Its exact cached
 * proof stays immutable until submit or retirement, including WSI BUSY. */
int evnc_sparse_stage(struct evnc_sparse_lease *, const struct evnc_sparse_bridge *,
    struct evnc_vk_live_wsi *, uint64_t capture);
int evnc_sparse_submit(struct evnc_sparse_lease *, struct evnc_vk_live_wsi *, uint64_t capture);
int evnc_sparse_advance(struct evnc_sparse_lease *, const struct evnc_sparse_bridge *,
    struct evnc_vk_live_wsi *, uint64_t capture);
bool evnc_sparse_ack(struct evnc_sparse_lease *, const struct evnc_sparse_bridge *,
    struct evnc_vk_live_wsi *, uint64_t capture);
#endif
