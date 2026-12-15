/* SPDX-License-Identifier: MIT */
#ifndef EVNC_VULKAN_LIVE_WSI_H
#define EVNC_VULKAN_LIVE_WSI_H
#include "wsi.h"
#include <stddef.h>
#include <stdbool.h>

/* Worker-confined, process-wide single active or retiring owner. No calls
 * on UI/input/reader threads. Native handle is never freed by a timeout.
 * Call close only after retire; BUSY/BLOCKED leave the handle owned.
 */
struct evnc_vk_live_wsi;
/* Snapshot under caller's exclusive admission gate; not itself a reservation. */
int evnc_vk_live_unoccupied(void);
enum evnc_vk_live_result {
    EVNC_LIVE_OK = 0, EVNC_LIVE_BUSY = 1, EVNC_LIVE_RETIRED = 2,
    EVNC_LIVE_BLOCKED = 3, EVNC_LIVE_INVALID = 4
};
struct evnc_vk_live_stats {
    uint64_t acquired, submitted, presents, retired, released;
    uint32_t image_count, in_flight, pending, held_image;
    uint32_t accepting, blocked;
    int32_t vk_result;
};
typedef void (*evnc_vk_release_platform)(void *);
/* Caller must retain context until release; reserve is synchronous, returns
 * zero only after reserving both actual allocation sizes. No Rust unwind. */
struct evnc_vk_memory_owner {
    void *context;
    int32_t (*reserve)(void *, uint64_t, uint64_t);
    void (*release)(void *);
};
/* Packed 4-byte texels, at most 32 disjoint texture regions per batch.
 * All descriptor and fill-context pointers are synchronous/borrowed. */
#define EVNC_VK_MAX_BATCH_REGIONS 32u
struct evnc_vk_batch_region {uint32_t x,y,width,height,offset;};
/* A valid power-of-two canonical grid is required for Compute only.
 * The packed phase is the crop's absolute origin modulo the grid. */
struct evnc_vk_tile_grid {uint32_t width,height,phase;};
static inline bool evnc_vk_tile_grid_valid(struct evnc_vk_tile_grid g) {
    return g.width>=8 && g.width<=128 && !(g.width&(g.width-1))
        && g.height>=8 && g.height<=128 && !(g.height&(g.height-1))
        && (g.phase&65535u)<g.width && (g.phase>>16)<g.height;
}
struct evnc_vk_upload_batch {
    const struct evnc_vk_batch_region *regions;
    uint32_t count, bytes;
    struct evnc_vk_tile_grid grid; /* zero for linear Transfer */
};
bool evnc_vk_live_is_compute(const struct evnc_vk_live_wsi *);
/* Last observed queue state on this worker. No poll or driver query. */
bool evnc_vk_live_submission_pending(const struct evnc_vk_live_wsi *);
struct evnc_vk_upload {
    uint32_t x, y, width, height;
    size_t stride, length;
    const void *pixels; /* tightly packed or strided native texture format */
};
/* Cold owner evidence: no driver query or frame-path counter update. */
struct evnc_vk_live_geometry {
    uint32_t texture_width, texture_height, surface_width, surface_height;
    uint32_t swapchain_width, swapchain_height, current_transform, pre_transform, shader_transform;
};
void evnc_vk_live_geometry(const struct evnc_vk_live_wsi *, struct evnc_vk_live_geometry *);
/* Per texture transaction, host monotonic time only. Fence-observed latency
 * includes scheduling and driver polling; never interpreted as GPU execution. */
/* Only actual driver recording calls, not replayed commands or GPU execution.
 * Counts are per accepted texture transaction; zero calls is not zero latency. */
struct evnc_vk_transfer_record_timing {
    uint64_t to_transfer_ns, copy_ns, to_sample_ns;
    uint64_t to_transfer_calls, copy_calls, to_sample_calls;
    uint32_t valid;
};
struct evnc_vk_upload_timing {
    uint64_t fill_ns, flush_ns, record_ns, submit_ns, fence_observed_ns, chunks, fences;
    uint32_t valid, fused;
    uint64_t record_reset_ns, record_begin_ns, record_transfer_ns, record_draw_ns, record_end_ns, record_cpu_ns;
    uint64_t record_cache_hits, record_cache_builds, compute_chunks, compute_fixed_draws;
    struct evnc_vk_transfer_record_timing transfer_api;
};
void evnc_vk_live_upload_timing(const struct evnc_vk_live_wsi *, struct evnc_vk_upload_timing *);
struct evnc_vk_texture_stats {
    uint64_t committed_version, submitted_version, uploaded_bytes, image_bytes, staging_bytes;
    uint32_t format, valid, transaction;
};
struct evnc_uvpp_arena;
/* Caller pins arena from open through proven close. No borrowed table until
 * the separate direct draw; Surface retirement never owns the VkDevice. */
enum evnc_vk_status evnc_vk_live_open_direct(uint32_t, uint32_t, uint32_t, uint32_t,
    evnc_vk_create_surface, void *, evnc_vk_release_platform, struct evnc_uvpp_arena *,
    struct evnc_vk_live_wsi **, int32_t *);
uint64_t evnc_vk_live_direct_duration_ns(const struct evnc_vk_live_wsi *);
enum evnc_vk_live_result evnc_vk_live_direct_draw(struct evnc_vk_live_wsi *, uint64_t);
enum evnc_vk_status evnc_vk_live_open_texture(uint32_t width, uint32_t height, uint64_t staging,
        const char *extension, evnc_vk_create_surface create, void *platform,
        evnc_vk_release_platform release_platform, const struct evnc_vk_memory_owner *,
        struct evnc_vk_live_wsi **out, int32_t *vk_result);
/* Explicit compute experiment. Staging argument includes the 1 KiB metadata tail;
 * callers must plan against staging - EVNC_COMPUTE_META_BYTES. V2 only. */
enum evnc_vk_status evnc_vk_live_open_sized_texture(uint32_t width, uint32_t height,
        uint32_t window_width, uint32_t window_height, uint64_t staging, bool compute,
        const char *extension, evnc_vk_create_surface create, void *platform,
        evnc_vk_release_platform release_platform, const struct evnc_vk_memory_owner *budget,
        struct evnc_vk_live_wsi **out, int32_t *vk_result);
enum evnc_vk_status evnc_vk_live_open_compute_texture(uint32_t width, uint32_t height, uint64_t staging,
        const char *extension, evnc_vk_create_surface create, void *platform,
        evnc_vk_release_platform release_platform, const struct evnc_vk_memory_owner *,
        struct evnc_vk_live_wsi **out, int32_t *vk_result);
enum evnc_vk_live_result evnc_vk_live_begin(struct evnc_vk_live_wsi *, uint64_t base, uint64_t target, uint32_t seed);
enum evnc_vk_live_result evnc_vk_live_upload(struct evnc_vk_live_wsi *, const struct evnc_vk_upload *);
/* Fill exclusively mapped staging after readiness proof. Return exact
 * bytes written; anything else rejects the chunk before submission.
 * Format describes staging bytes, not necessarily the image format:
 * compute requests tile-packed BGRA8 (shader converts to RGBA8); transfer uses
 * linear bytes in image format. The batch grid binds the encoding.
 * Callback must not reenter the owner or retain its pointer. */
typedef int64_t (*evnc_vk_fill_staging)(void *, uint64_t version, uint32_t format,
    void *destination, size_t length);
enum evnc_vk_live_result evnc_vk_live_upload_fill(struct evnc_vk_live_wsi *,
    uint32_t x, uint32_t y, uint32_t width, uint32_t height, evnc_vk_fill_staging, void *context);
/* Final band of a complete caller-validated plan. BUSY never calls fill;
 * success queues upload + draw atomically in one flight and commits the
 * exact target. No host wait for the final combined submission. */
enum evnc_vk_live_result evnc_vk_live_finish_fill(struct evnc_vk_live_wsi *,
    uint32_t x, uint32_t y, uint32_t width, uint32_t height, evnc_vk_fill_staging, void *context);
/* Sparse transaction requires an exact byte budget from the trusted plan.
 * V1 upload is forbidden within it. No partial commit before all bytes.
 * CPU Lease proof is still required; bytes alone do not certify coverage. */
enum evnc_vk_live_result evnc_vk_live_begin_batch(struct evnc_vk_live_wsi *,
    uint64_t base, uint64_t target, uint32_t seed, uint64_t planned_bytes);
enum evnc_vk_live_result evnc_vk_live_upload_batch_fill(struct evnc_vk_live_wsi *,
    const struct evnc_vk_upload_batch *, evnc_vk_fill_staging, void *context);
/* Final exact sparse batch: upload, sample and present in one submission.
 * All BUSY paths precede the fill; the remaining byte budget must match. */
enum evnc_vk_live_result evnc_vk_live_finish_batch_fill(struct evnc_vk_live_wsi *,
    const struct evnc_vk_upload_batch *, evnc_vk_fill_staging, void *context);
enum evnc_vk_live_result evnc_vk_live_commit(struct evnc_vk_live_wsi *);
enum evnc_vk_live_result evnc_vk_live_abort(struct evnc_vk_live_wsi *);
void evnc_vk_live_texture_stats(const struct evnc_vk_live_wsi *, struct evnc_vk_texture_stats *);
enum evnc_vk_status evnc_vk_live_open(uint32_t width, uint32_t height,
        const char *extension, evnc_vk_create_surface create, void *platform,
        evnc_vk_release_platform release_platform, struct evnc_vk_live_wsi **out, int32_t *vk_result);
enum evnc_vk_live_result evnc_vk_live_frame(struct evnc_vk_live_wsi *, uint32_t rgba);
enum evnc_vk_live_result evnc_vk_live_poll(struct evnc_vk_live_wsi *);
/* Only after a successful direct draw; BUSY can omit unrelated WSI checks.
 * OK still requires the same full owner proof as evnc_vk_live_poll. */
enum evnc_vk_live_result evnc_vk_live_poll_direct_completion(struct evnc_vk_live_wsi *);
enum evnc_vk_live_result evnc_vk_live_prepare_final_batch(struct evnc_vk_live_wsi *,
    const struct evnc_vk_upload_batch *, evnc_vk_fill_staging, void *context);
enum evnc_vk_live_result evnc_vk_live_submit_final_batch(struct evnc_vk_live_wsi *,
    const struct evnc_vk_upload_batch *);
bool evnc_vk_live_surface_changed(const struct evnc_vk_live_wsi *);
bool evnc_vk_live_graphics_released(const struct evnc_vk_live_wsi *owner);
void evnc_vk_live_retire(struct evnc_vk_live_wsi *);
enum evnc_vk_live_result evnc_vk_live_close(struct evnc_vk_live_wsi **);
void evnc_vk_live_stats(const struct evnc_vk_live_wsi *, struct evnc_vk_live_stats *);
/* Hold an acquired image without submitting; test the real cancel/release
 * path. Not exported in the future production build. */
#ifdef EVNC_LIVE_TEST
int evnc_vk_live_test_retirement(void);
/* Deterministically exercise retry-before-fill on the real worker. */
void evnc_vk_live_test_busy_batches(struct evnc_vk_live_wsi *, uint32_t);
VkImageLayout evnc_vk_live_test_texture_layout(const struct evnc_vk_live_wsi *);
enum evnc_vk_status evnc_vk_live_test_open_rotated_texture(uint32_t, uint32_t, uint64_t,
        const char *, evnc_vk_create_surface, void *, const struct evnc_vk_memory_owner *,
        VkSurfaceTransformFlagBitsKHR, uint32_t compute, struct evnc_vk_live_wsi **, int32_t *);
enum evnc_vk_live_result evnc_vk_live_test_acquire(struct evnc_vk_live_wsi *);
enum evnc_vk_live_result evnc_vk_live_test_readback(struct evnc_vk_live_wsi *,
        const uint8_t **pixels, uint32_t *y, uint32_t *height, uint32_t *format);
#endif
#endif
