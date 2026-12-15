/* SPDX-License-Identifier: MIT
 * Persistent, non-aborting WSI ownership. Graphics clear is a temporary
 * renderer; the desktop sampler will replace it in the next increment.
 */
#define _POSIX_C_SOURCE 200809L
#include "live_wsi.h"
#include "wsi_resources.h"
#include "live_texture.h"
#include "unified_arena.h"
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static atomic_bool occupied = ATOMIC_VAR_INIT(false);
int evnc_vk_live_unoccupied(void) { return !atomic_load(&occupied); }
/* One exact cached geometry and one probationary geometry per submission role.
 * No borrowed descriptors, pixels, Lease pointers, or unbounded cache. */
struct transfer_key {
    VkImageLayout layout;
    uint32_t count, bytes;
    struct evnc_vk_batch_region regions[EVNC_VK_MAX_BATCH_REGIONS];
};
struct transfer_cache {
    VkCommandBuffer command;
    struct transfer_key recorded, candidate;
};
_Static_assert(sizeof(struct evnc_vk_batch_region) == 5 * sizeof(uint32_t), "packed region key");
_Static_assert(sizeof(struct transfer_cache) <= 1408, "bounded transfer cache metadata");
struct evnc_vk_live_wsi {
    struct evnc_vk_platform platform;
    struct evnc_uvpp_arena *arena;
    VkQueryPool timestamps;
    PFN_vkDestroyQueryPool destroy_queries;
    PFN_vkCmdResetQueryPool reset_queries;
    PFN_vkCmdWriteTimestamp write_timestamp;
    PFN_vkGetQueryPoolResults query_results;
    struct evnc_wsi_resources r;
    struct evnc_live_texture texture;
    uint64_t submitted_version, direct_version;
    bool textured;
    /* Independent non-transient pool: the primary upload pool may reset
     * after each completed submission without invalidating the static draw. */
    VkCommandPool draw_pool;
    VkCommandBuffer draw_command;
    VkCommandBuffer compute_draws[EVNC_WSI_MAX_IMAGES];
    /* At most two reusable transfer commands, one per submission role. */
    struct transfer_cache transfers[2];
    struct transfer_key final_staged;
    struct evnc_vk_tile_grid final_grid;
    PFN_vkCmdExecuteCommands execute;
#ifdef EVNC_LIVE_TEST
    uint32_t readback_y, readback_height, next_readback_y;
    bool readback_pending;
    uint32_t test_busy_batches;
#endif
    void *window;
    evnc_vk_release_platform release_window;
    VkFence acquire_done;
    uint32_t index;
    bool accepting, blocked, device_lost, held, flight, acquire_pending;
    struct evnc_vk_live_stats stats;
    struct evnc_vk_upload_timing upload_timing;
    uint64_t upload_submitted_at;
    bool upload_pending;
};

static uint64_t monotonic_ns(void) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return 0;
    return (uint64_t)now.tv_sec * 1000000000u + (uint64_t)now.tv_nsec;
}
static void record_interval(struct evnc_vk_live_wsi *o, uint64_t *total, uint64_t start, uint64_t end) {
    if (!start || end < start || UINT64_MAX - *total < end - start) o->upload_timing.valid = 0;
    else *total += end - start;
}
static uint64_t thread_cpu_ns(void) {
    struct timespec now;
    if (clock_gettime(CLOCK_THREAD_CPUTIME_ID, &now) != 0) return 0;
    return (uint64_t)now.tv_sec * 1000000000u + (uint64_t)now.tv_nsec;
}
static void record_boundary(struct evnc_vk_live_wsi *o, uint64_t *total, uint64_t *previous) {
    if (!*previous) return;
    uint64_t now = monotonic_ns();
    record_interval(o, total, *previous, now);
    *previous = now;
}
/* Optional device timestamps: no queue waits or CPU elapsed-time substitution.
 * A single flight means all immutable primaries can share two query indices. */
static void prepare_queries(struct evnc_vk_live_wsi *o) {
    const struct evnc_vk_surface_context *s = &o->platform.surface;
    if (!o->arena || !s->timestamp_bits || s->timestamp_bits > 64 || !(s->timestamp_period > 0)) return;
    PFN_vkCreateQueryPool create = (PFN_vkCreateQueryPool)s->get_device(s->device,"vkCreateQueryPool");
    o->destroy_queries = (PFN_vkDestroyQueryPool)s->get_device(s->device,"vkDestroyQueryPool");
    o->reset_queries = (PFN_vkCmdResetQueryPool)s->get_device(s->device,"vkCmdResetQueryPool");
    o->write_timestamp = (PFN_vkCmdWriteTimestamp)s->get_device(s->device,"vkCmdWriteTimestamp");
    o->query_results = (PFN_vkGetQueryPoolResults)s->get_device(s->device,"vkGetQueryPoolResults");
    if (!create || !o->destroy_queries || !o->reset_queries || !o->write_timestamp || !o->query_results) return;
    const VkQueryPoolCreateInfo info = {.sType=VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO,
        .queryType=VK_QUERY_TYPE_TIMESTAMP, .queryCount=2};
    VkResult status = create(s->device,&info,NULL,&o->timestamps);
    if (status != VK_SUCCESS) o->timestamps = VK_NULL_HANDLE;
    if (status == VK_ERROR_DEVICE_LOST) evnc_uvpp_lost(o->arena);
}
uint64_t evnc_vk_live_direct_duration_ns(const struct evnc_vk_live_wsi *o) {
    if (!o || !o->timestamps || o->flight || !o->submitted_version) return 0;
    const struct evnc_vk_surface_context *s = &o->platform.surface;
    uint64_t times[2] = {0,0};
    VkResult status = o->query_results(s->device,o->timestamps,0,2,sizeof(times),times,
        sizeof(uint64_t),VK_QUERY_RESULT_64_BIT);
    if (status == VK_ERROR_DEVICE_LOST) evnc_uvpp_lost(o->arena);
    if (status != VK_SUCCESS) return 0;
    uint64_t mask = UINT64_MAX >> (64-s->timestamp_bits);
    double ns = (double)((times[1] - times[0]) & mask) * s->timestamp_period;
    return ns > 0 && ns < (double)INT64_MAX ? (uint64_t)ns : 0;
}
/* Fixed pipeline, descriptor and viewport for the lifetime of this owner.
 * Inherit compatible render pass; framebuffer is selected by the primary.
 * Flight<=1 means no simultaneous-use flag or per-image secondary is needed. */
static VkResult prepare_static_draw(struct evnc_vk_live_wsi *o) {
    struct evnc_wsi_resources *r = &o->r;
    const struct evnc_vk_surface_context *surface = &o->platform.surface;
    if (o->texture.compute || o->arena) {
        /* Each framebuffer has one immutable primary. Acquired index and the
         * existing single Flight proof select it; no per-frame draw recording. */
        const VkCommandPoolCreateInfo pool = {.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
            .queueFamilyIndex = surface->family};
        VkResult result = r->create_pool(r->device, &pool, NULL, &o->draw_pool);
        if (result != VK_SUCCESS) return result;
        const VkCommandBufferAllocateInfo allocation = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
            .commandPool = o->draw_pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = r->count};
        result = r->allocate_command(r->device, &allocation, o->compute_draws);
        if (result != VK_SUCCESS) return result;
        const VkCommandBufferBeginInfo begin = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        const VkClearValue clear = {0};
        prepare_queries(o);
        for (uint32_t i = 0; i < r->count; ++i) {
            VkCommandBuffer cmd = o->compute_draws[i];
            result = r->begin(cmd, &begin);
            if (result != VK_SUCCESS) return result;
            const VkRenderPassBeginInfo pass = {.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
                .renderPass = r->renderpass, .framebuffer = r->slots[i].framebuffer,
                .renderArea = {{0, 0}, r->extent}, .clearValueCount = 1, .pClearValues = &clear};
            if (o->timestamps) {
                o->reset_queries(cmd,o->timestamps,0,2);
                o->write_timestamp(cmd,VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,o->timestamps,0);
            }
            r->begin_pass(cmd, &pass, VK_SUBPASS_CONTENTS_INLINE);
            evnc_desktop_pipeline_record(&o->texture.pipeline, cmd);
            r->end_pass(cmd);
            if (o->timestamps) o->write_timestamp(cmd,VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,o->timestamps,1);
            result = r->end(cmd);
            if (result != VK_SUCCESS) return result;
        }
        return VK_SUCCESS;
    }
    o->execute = (PFN_vkCmdExecuteCommands)surface->get_device(r->device, "vkCmdExecuteCommands");
    if (!o->execute) return VK_ERROR_EXTENSION_NOT_PRESENT;
    const VkCommandPoolCreateInfo pool = {.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, .queueFamilyIndex = surface->family};
    VkResult result = r->create_pool(r->device, &pool, NULL, &o->draw_pool);
    if (result != VK_SUCCESS) return result;
    const VkCommandBufferAllocateInfo allocate = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = o->draw_pool, .level = VK_COMMAND_BUFFER_LEVEL_SECONDARY, .commandBufferCount = 1};
    result = r->allocate_command(r->device, &allocate, &o->draw_command);
    if (result != VK_SUCCESS) return result;
    const VkCommandBufferInheritanceInfo inherit = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_INHERITANCE_INFO,
        .renderPass = r->renderpass, .subpass = 0};
    const VkCommandBufferBeginInfo begin = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_RENDER_PASS_CONTINUE_BIT, .pInheritanceInfo = &inherit};
    result = r->begin(o->draw_command, &begin);
    if (result != VK_SUCCESS) return result;
    evnc_desktop_pipeline_record(&o->texture.pipeline, o->draw_command);
    return r->end(o->draw_command);
}
static void destroy_static_draw(struct evnc_vk_live_wsi *o) {
    if (o->draw_pool) o->r.destroy_pool(o->r.device, o->draw_pool, NULL);
    if (o->timestamps) o->destroy_queries(o->r.device,o->timestamps,NULL);
}
/* The canonical two-band full-width geometry gets immediate admission.
 * Other exact shapes must recur before replacing a cached command. */
static bool dense_band(const struct evnc_live_texture *t, const struct evnc_vk_upload_batch *b, bool final) {
    if (!b || b->count != 1 || t->seed) return false;
    const struct evnc_vk_surface_context *s = &t->platform->surface;
    const struct evnc_vk_batch_region *r = b->regions;
    const uint64_t row = (uint64_t)s->width * 4;
    if (!row || r->x || r->offset || r->width != s->width) return false;
    const uint64_t split = t->capacity / row;
    if (!split || split >= s->height || s->height - split > split) return false;
    if (final) return t->layout == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL
        && r->y == split && r->height == s->height - split && t->batch_remaining == b->bytes;
    return t->layout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL && !r->y && r->height == split
        && t->batch_remaining == row * s->height;
}
static bool transfer_matches(const struct transfer_key *key, const struct evnc_live_texture *t,
        const struct evnc_vk_upload_batch *b) {
    return key->count == b->count && key->bytes == b->bytes && key->layout == t->layout
        && memcmp(key->regions, b->regions, (size_t)b->count * sizeof(*b->regions)) == 0;
}
static void transfer_remember(struct transfer_key *key, const struct evnc_live_texture *t,
        const struct evnc_vk_upload_batch *b) {
    key->layout = t->layout;
    key->count = b->count;
    key->bytes = b->bytes;
    memcpy(key->regions, b->regions, (size_t)b->count * sizeof(*b->regions));
}
/* Called once after readiness and exact staging fill, never on BUSY.
 * A single different shape stays dynamic; it cannot evict a hot entry.
 * The exact ordered region list and old layout are part of the proof.
 * Final and non-final commands live in separate slots (different barriers). */
static struct transfer_cache *select_transfer(struct evnc_vk_live_wsi *o,
        const struct evnc_vk_upload_batch *b, bool final) {
    struct transfer_cache *cache = &o->transfers[final ? 1 : 0];
    const struct evnc_live_texture *t = &o->texture;
    if (!b || t->seed) {
        cache->candidate.count = 0;
        return NULL;
    }
    if ((cache->command && transfer_matches(&cache->recorded, t, b))
            || dense_band(t, b, final) || transfer_matches(&cache->candidate, t, b)) {
        cache->candidate.count = 0;
        return cache;
    }
    transfer_remember(&cache->candidate, t, b);
    return NULL;
}
static VkResult cached_transfer(struct evnc_vk_live_wsi *o, struct transfer_cache *cache,
        const struct evnc_vk_upload_batch *b, bool final, VkCommandBuffer *out) {
    if (cache->command && transfer_matches(&cache->recorded, &o->texture, b)) {
        ++o->upload_timing.record_cache_hits;
        *out = cache->command;
        return VK_SUCCESS;
    }
    struct evnc_wsi_resources *r = &o->r;
    if (!cache->command) {
        const VkCommandBufferAllocateInfo allocate = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
            .commandPool = o->draw_pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1};
        VkResult result = r->allocate_command(r->device, &allocate, &cache->command);
        if (result != VK_SUCCESS) return result;
    }
    /* The pool allows individual reset; vkBeginCommandBuffer implicitly
     * resets an executable buffer. Every caller has proved no pending flight.
     * Never reset the shared static draw or allocate a third transfer buffer. */
    const VkCommandBufferBeginInfo begin = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    VkResult result = r->begin(cache->command, &begin);
    if (result != VK_SUCCESS) return result;
    evnc_live_texture_record_batch(&o->texture, cache->command, b);
    if (final) evnc_live_texture_record_sample(&o->texture, cache->command, true);
    result = r->end(cache->command);
    if (result != VK_SUCCESS) return result;
    transfer_remember(&cache->recorded, &o->texture, b);
    *out = cache->command;
    ++o->upload_timing.record_cache_builds;
    return VK_SUCCESS;
}
static void upload_fence_observed(struct evnc_vk_live_wsi *o) {
    if (!o->upload_pending) return;
    record_interval(o, &o->upload_timing.fence_observed_ns, o->upload_submitted_at, monotonic_ns());
    ++o->upload_timing.fences;
    o->upload_pending = false;
}

/* Only an actual Vulkan DEVICE_LOST result makes fence proof unnecessary.
 * An arena invalidated by a watchdog is NOT proof that its GPU stopped. */
static enum evnc_vk_live_result retire_error(struct evnc_vk_live_wsi *o, VkResult result) {
    o->accepting = false;
    if (!o->stats.vk_result || result == VK_ERROR_DEVICE_LOST) o->stats.vk_result = result;
    if (result == VK_ERROR_DEVICE_LOST) {
        o->device_lost = true;
        evnc_uvpp_lost(o->arena);
    }
    return EVNC_LIVE_RETIRED;
}
static enum evnc_vk_live_result blocked(struct evnc_vk_live_wsi *o, VkResult result) {
    retire_error(o, result);
    if (o->device_lost) return EVNC_LIVE_RETIRED;
    o->blocked = true;
    return EVNC_LIVE_BLOCKED;
}
static bool allocation_failure(VkResult result) {
    return result == VK_ERROR_OUT_OF_HOST_MEMORY || result == VK_ERROR_OUT_OF_DEVICE_MEMORY;
}
static bool presentation_may_have_queued(VkResult result) {
    /* vkQueuePresentKHR can enqueue wait semaphores even on WSI rejection.
     * Accept retirement only if its present fence really signals. */
    return result == VK_SUCCESS || result == VK_SUBOPTIMAL_KHR ||
           result == VK_ERROR_OUT_OF_DATE_KHR || result == VK_ERROR_SURFACE_LOST_KHR ||
           result == VK_ERROR_FULL_SCREEN_EXCLUSIVE_MODE_LOST_EXT;
}

static enum evnc_vk_status attach_surface(struct evnc_vk_live_wsi *o, uint32_t width,
        uint32_t height, const struct evnc_vk_surface_request *request, int32_t *result) {
    if (atomic_load(&o->arena->lost) || atomic_load(&o->arena->detached)) return EVNC_VK_NO_DEVICE;
    const struct evnc_vk_platform *parent = &o->arena->device;
    struct evnc_vk_surface_context *s = &o->platform.surface;
    // Borrow only the immutable device context. Never copy loader ownership.
    *s = parent->surface;
    s->width = width; s->height = height;
    o->platform.destroy_surface = parent->destroy_surface;
    o->platform.requirements.format = VK_FORMAT_B8G8R8A8_UNORM;
    PFN_vkGetPhysicalDeviceSurfaceSupportKHR support = (PFN_vkGetPhysicalDeviceSurfaceSupportKHR)
        s->get_instance(s->instance, "vkGetPhysicalDeviceSurfaceSupportKHR");
    if (!support || !parent->destroy_surface) return EVNC_VK_MISSING_ENTRY;
    *result = request->create(s->instance, s->get_instance, request->platform, &s->surface);
    if (*result != VK_SUCCESS) return EVNC_VK_DRIVER_FAILURE;
    VkBool32 yes = VK_FALSE;
    *result = support(s->physical, s->family, s->surface, &yes);
    return *result == VK_SUCCESS && yes ? EVNC_VK_OK : EVNC_VK_SURFACE_UNSUPPORTED;
}
static void close_platform(struct evnc_vk_live_wsi *o) {
    if (!o->arena) { evnc_vk_platform_close(&o->platform); return; }
    struct evnc_vk_surface_context *s = &o->platform.surface;
    if (s->surface) o->platform.destroy_surface(s->instance, s->surface, NULL);
}

static enum evnc_vk_status open_owner(struct evnc_uvpp_arena *arena, uint32_t width, uint32_t height, uint64_t staging,
        uint32_t window_width, uint32_t window_height,
        const char *extension, evnc_vk_create_surface create, void *platform,
        evnc_vk_release_platform release_platform, const struct evnc_vk_memory_owner *budget,
        VkSurfaceTransformFlagBitsKHR test_transform, bool compute, struct evnc_vk_live_wsi **out, int32_t *vk_result) {
    if (!out || *out || !vk_result || !platform) return EVNC_VK_INVALID_ARGUMENT;
    *vk_result = VK_SUCCESS;
    bool expected = false;
    if (!atomic_compare_exchange_strong(&occupied, &expected, true)) return EVNC_VK_BUDGET_REJECTED;
    struct evnc_vk_live_wsi *o = calloc(1, sizeof(*o));
    enum evnc_vk_status status = EVNC_VK_DRIVER_FAILURE;
    if (!o) goto failure;
    const struct evnc_vk_surface_request request = {.extension = extension, .create = create, .platform = platform};
    o->arena = arena;
    if (arena) status = attach_surface(o, width, height, &request, vk_result);
    else status = budget ? (compute ? evnc_vk_platform_open_compute_texture(width, height, staging, &request, &o->platform, vk_result)
                    : evnc_vk_platform_open_texture(width, height, staging, &request, &o->platform, vk_result))
                    : evnc_vk_platform_open(width, height, &request, &o->platform, vk_result);
    if (status != EVNC_VK_OK) goto failure;
    struct evnc_vk_wsi_report report = {0};
    VkResult result = VK_SUCCESS;
    bool verify_output = false;
#ifdef EVNC_LIVE_TEST
    verify_output = budget != NULL;
#endif
    // Only WSI uses the destination extent. Allocation, sparse damage and compute use the crop.
    struct evnc_vk_surface_context window = o->platform.surface;
    window.width = window_width;
    window.height = window_height;
    status = evnc_wsi_resources_create(&o->r, &window, verify_output, budget != NULL || arena != NULL,
        test_transform, &report, &result);
    *vk_result = result;
    if (status != EVNC_VK_OK) goto failure;
    if (!o->r.release_images) {status = EVNC_VK_MISSING_ENTRY; goto failure;}
    const VkFenceCreateInfo info = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    result = o->r.create_fence(o->r.device, &info, NULL, &o->acquire_done);
    *vk_result = result;
    if (result != VK_SUCCESS) {status = EVNC_VK_DRIVER_FAILURE; goto failure;}
    if (budget || arena) {
        if (arena) {
            o->texture.platform = &o->platform;
            status = evnc_desktop_pipeline_direct(&o->texture.pipeline, &o->platform.surface, arena,
                o->r.renderpass, o->r.extent, o->r.texture_transform, &result);
        } else status = evnc_live_texture_create(&o->texture, &o->platform, staging, budget,
            o->r.renderpass, o->r.extent, o->r.texture_transform, compute, &result);
        *vk_result = result;
        if (status != EVNC_VK_OK) goto failure;
        result = prepare_static_draw(o);
        *vk_result = result;
        if (result != VK_SUCCESS) {status = EVNC_VK_DRIVER_FAILURE; goto failure;}
        o->textured = true;
    }
    o->window = platform; o->release_window = release_platform;
    o->accepting = true;
    o->stats.image_count = o->r.count;
    *out = o;
    return EVNC_VK_OK;
failure:
    if (o) {
        destroy_static_draw(o);
        evnc_live_texture_destroy(&o->texture);
        if (o->acquire_done) o->r.destroy_fence(o->r.device, o->acquire_done, NULL);
        evnc_wsi_resources_destroy(&o->r);
        if (*vk_result == VK_ERROR_DEVICE_LOST) evnc_uvpp_lost(arena);
        close_platform(o);
        free(o);
    }
    atomic_store(&occupied, false);
    return status;
}

enum evnc_vk_status evnc_vk_live_open_direct(uint32_t width, uint32_t height,
        uint32_t window_width, uint32_t window_height, evnc_vk_create_surface create, void *platform,
        evnc_vk_release_platform release_platform, struct evnc_uvpp_arena *arena,
        struct evnc_vk_live_wsi **out, int32_t *result) {
    if (!arena || !create || !width || !height || !window_width || !window_height ||
        width > arena->device.surface.width || height > arena->device.surface.height ||
        window_width > width || window_height > height) return EVNC_VK_INVALID_ARGUMENT;
    evnc_uvpp_surface_lock();
    enum evnc_vk_status status = open_owner(arena, width, height, 0, window_width, window_height,
        NULL, create, platform, release_platform, NULL, 0, false, out, result);
    evnc_uvpp_surface_unlock();
    return status;
}
enum evnc_vk_status evnc_vk_live_open(uint32_t width, uint32_t height,
        const char *extension, evnc_vk_create_surface create, void *platform,
        evnc_vk_release_platform release_platform, struct evnc_vk_live_wsi **out, int32_t *vk_result) {
    return open_owner(NULL, width, height, 0, width, height, extension, create, platform, release_platform, NULL, 0, false, out, vk_result);
}
enum evnc_vk_status evnc_vk_live_open_texture(uint32_t width, uint32_t height, uint64_t staging,
        const char *extension, evnc_vk_create_surface create, void *platform,
        evnc_vk_release_platform release_platform, const struct evnc_vk_memory_owner *budget,
        struct evnc_vk_live_wsi **out, int32_t *vk_result) {
    if (!budget || !budget->context || !budget->reserve || !budget->release)
        return EVNC_VK_INVALID_ARGUMENT;
    return open_owner(NULL, width, height, staging, width, height, extension, create, platform, release_platform, budget, 0, false, out, vk_result);
}
enum evnc_vk_status evnc_vk_live_open_sized_texture(uint32_t width, uint32_t height,
        uint32_t window_width, uint32_t window_height, uint64_t staging, bool compute,
        const char *extension, evnc_vk_create_surface create, void *platform,
        evnc_vk_release_platform release_platform, const struct evnc_vk_memory_owner *budget,
        struct evnc_vk_live_wsi **out, int32_t *vk_result) {
    if (!window_width || !window_height || window_width > width || window_height > height
            || !budget || !budget->context || !budget->reserve || !budget->release
            || staging < (uint64_t)width * 4 + (compute ? EVNC_COMPUTE_META_BYTES : 0u))
        return EVNC_VK_INVALID_ARGUMENT;
    return open_owner(NULL, width, height, staging, window_width, window_height, extension, create, platform,
                      release_platform, budget, 0, compute, out, vk_result);
}
enum evnc_vk_status evnc_vk_live_open_compute_texture(uint32_t width, uint32_t height, uint64_t staging,
        const char *extension, evnc_vk_create_surface create, void *platform,
        evnc_vk_release_platform release_platform, const struct evnc_vk_memory_owner *budget,
        struct evnc_vk_live_wsi **out, int32_t *vk_result) {
    if (!budget || !budget->context || !budget->reserve || !budget->release
            || staging <= EVNC_COMPUTE_META_BYTES || staging - EVNC_COMPUTE_META_BYTES < (uint64_t)width * 4)
        return EVNC_VK_INVALID_ARGUMENT;
    return open_owner(NULL, width, height, staging, width, height, extension, create, platform, release_platform, budget, 0, true, out, vk_result);
}
#ifdef EVNC_LIVE_TEST
enum evnc_vk_status evnc_vk_live_test_open_rotated_texture(uint32_t width, uint32_t height, uint64_t staging,
        const char *extension, evnc_vk_create_surface create, void *platform,
        const struct evnc_vk_memory_owner *budget, VkSurfaceTransformFlagBitsKHR transform, uint32_t compute,
        struct evnc_vk_live_wsi **out, int32_t *vk_result) {
    if (!budget || !budget->context || !budget->reserve || !budget->release || !transform || compute > 1)
        return EVNC_VK_INVALID_ARGUMENT;
    return open_owner(NULL, width, height, staging, width, height, extension, create, platform, NULL, budget, transform, compute != 0, out, vk_result);
}
#endif
static enum evnc_vk_live_result poll_owner(struct evnc_vk_live_wsi *o, bool direct_pending) {
    if (!o) return EVNC_LIVE_INVALID;
    if (o->device_lost) return EVNC_LIVE_RETIRED;
    // Invalid data forbids new work. A timeout is not a retirement proof:
    // still query independent graphics, acquire and present fences.
    if (o->arena && (atomic_load(&o->arena->lost) || atomic_load(&o->arena->detached)))
        o->accepting = false;
    struct evnc_wsi_resources *r = &o->r;
    if (o->flight) {
        VkResult result = r->fence_status(r->device, r->submitted);
        if (result == VK_SUCCESS) {o->flight = false; upload_fence_observed(o);}
        else if (result == VK_NOT_READY && direct_pending && o->arena && o->accepting && !o->blocked && !o->held) {
            // A successful direct draw already queued present. Acquire/present
            // proof is still required before ACK, but cannot advance this flight.
            return EVNC_LIVE_BUSY;
        } else if (result != VK_NOT_READY) {
            retire_error(o, result);
            if (o->device_lost) return EVNC_LIVE_RETIRED;
        }
    }
    if (o->acquire_pending) {
        VkResult result = r->fence_status(r->device, o->acquire_done);
        if (result == VK_SUCCESS) o->acquire_pending = false;
        else if (result != VK_NOT_READY) {
            retire_error(o, result);
            if (o->device_lost) return EVNC_LIVE_RETIRED;
        }
    }
    uint32_t pending = 0;
    for (uint32_t i = 0; i < r->count; ++i) {
        struct evnc_wsi_slot *s = &r->slots[i];
        if (!s->pending) continue;
        VkResult result = r->fence_status(r->device, s->presented);
        if (result == VK_SUCCESS) {s->pending = false; ++o->stats.retired;}
        else {
            ++pending;
            if (result != VK_NOT_READY) {
                retire_error(o, result);
                if (o->device_lost) return EVNC_LIVE_RETIRED;
            }
        }
    }
    /* A successful acquire may be cancelled before queue submission.
     * Prove acquire fence completion and prior present retirement; release
     * image via maintenance1. Its signaled semaphore is never reused. */
    if (!o->accepting && !o->blocked && o->held && !o->acquire_pending && !o->flight && !r->slots[o->index].pending) {
        const VkReleaseSwapchainImagesInfoEXT release = {
            .sType = VK_STRUCTURE_TYPE_RELEASE_SWAPCHAIN_IMAGES_INFO_EXT,
            .swapchain = r->swapchain, .imageIndexCount = 1, .pImageIndices = &o->index
        };
        VkResult result = r->release_images(r->device, &release);
        if (result != VK_SUCCESS) {
            retire_error(o, result);
            /* A temporary allocation failure does not release the image. */
            if (allocation_failure(result)) return EVNC_LIVE_BUSY;
            return blocked(o, result);
        }
        o->held = false;
        ++o->stats.released;
    }
    if (o->blocked && !o->flight && !o->acquire_pending && pending == 0) return EVNC_LIVE_BLOCKED;
    if (!o->accepting)
        return o->flight || o->held || o->acquire_pending || pending ? EVNC_LIVE_BUSY : EVNC_LIVE_RETIRED;
    return o->flight || o->acquire_pending || (o->held && r->slots[o->index].pending)
        ? EVNC_LIVE_BUSY : EVNC_LIVE_OK;
}

enum evnc_vk_live_result evnc_vk_live_poll(struct evnc_vk_live_wsi *o) {
    return poll_owner(o, false);
}

enum evnc_vk_live_result evnc_vk_live_poll_direct_completion(struct evnc_vk_live_wsi *o) {
    return poll_owner(o, true);
}

static enum evnc_vk_live_result acquire_image(struct evnc_vk_live_wsi *o) {
    if (o->held) return EVNC_LIVE_OK;
    struct evnc_wsi_resources *r = &o->r;
    VkResult result = r->reset_fences(r->device, 1, &o->acquire_done);
    if (result != VK_SUCCESS) return retire_error(o, result);
    uint32_t index = UINT32_MAX;
    result = r->acquire(r->device, r->swapchain, 0, r->acquired, o->acquire_done, &index);
    if (result == VK_NOT_READY || result == VK_TIMEOUT) return EVNC_LIVE_BUSY;
    if (result != VK_SUCCESS && result != VK_SUBOPTIMAL_KHR) {
        if (result == VK_ERROR_OUT_OF_DATE_KHR || result == VK_ERROR_SURFACE_LOST_KHR ||
            result == VK_ERROR_FULL_SCREEN_EXCLUSIVE_MODE_LOST_EXT || allocation_failure(result))
            return retire_error(o, result);
        return blocked(o, result);
    }
    if (index >= r->count) return blocked(o, VK_ERROR_UNKNOWN);
    o->index = index; o->held = true; o->acquire_pending = true; ++o->stats.acquired;
    if (result == VK_SUBOPTIMAL_KHR) return retire_error(o, result);
    return EVNC_LIVE_OK;
}

#ifdef EVNC_LIVE_TEST
static void record_readback(struct evnc_vk_live_wsi *o, VkImage image) {
    struct evnc_live_texture *t = &o->texture;
    struct evnc_wsi_resources *r = &o->r;
    uint32_t width = r->extent.width, height = r->extent.height;
    uint64_t rows = t->capacity / ((uint64_t)width * 4);
    uint32_t y = o->next_readback_y;
    uint32_t n = (uint32_t)(rows < height - y ? rows : height - y);
    o->readback_y = y; o->readback_height = n;
    o->next_readback_y = y + n == height ? 0 : y + n;
    const VkBufferImageCopy copy = {
        .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .imageOffset = {0, (int32_t)y, 0}, .imageExtent = {width, n, 1}
    };
    t->readback(r->command, image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, o->platform.staging, 1, &copy);
    const VkBufferMemoryBarrier host = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .buffer = o->platform.staging, .offset = 0, .size = (uint64_t)width * n * 4
    };
    const VkImageMemoryBarrier present = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, .newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = image, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}
    };
    t->barrier(r->command, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
        0, 0, NULL, 1, &host, 1, &present);
}
#endif

/* Shared staging preparation, only after a proven idle command/staging
 * allocation. No callback is ever invoked on a BUSY return. */
static enum evnc_vk_live_result stage_upload(struct evnc_vk_live_wsi *o, const struct evnc_vk_upload *u,
        evnc_vk_fill_staging fill, void *context) {
    struct evnc_live_texture *t = &o->texture;
    uint64_t started = monotonic_ns();
    size_t bytes = (size_t)u->width * u->height * 4;
    if (fill) {
        if (fill(context, t->target, o->platform.requirements.format, t->mapped, bytes) != (int64_t)bytes)
            return EVNC_LIVE_INVALID;
    } else evnc_live_texture_copy(t, u);
    uint64_t filled = monotonic_ns();
    record_interval(o, &o->upload_timing.fill_ns, started, filled);
    VkResult result = evnc_live_texture_flush(t, bytes);
    if (result != VK_SUCCESS) return retire_error(o, result);
    record_interval(o, &o->upload_timing.flush_ns, filled, monotonic_ns());
    return EVNC_LIVE_OK;
}

static enum evnc_vk_live_result stage_batch(struct evnc_vk_live_wsi *o,
        const struct evnc_vk_upload_batch *batch, evnc_vk_fill_staging fill, void *context) {
    struct evnc_live_texture *t = &o->texture;
    uint64_t started = monotonic_ns();
    struct evnc_compute_meta meta;
    if (t->compute && !evnc_compute_meta_build(o->platform.surface.width, o->platform.surface.height,
            t->capacity + EVNC_COMPUTE_META_BYTES, batch, &meta))
        return retire_error(o, VK_ERROR_UNKNOWN);
    /* Compute reads tile-packed little-endian BGRA words and swizzles in
     * the shader. Transfer still uses linear bytes in actual texture format. */
    uint32_t staging_format = t->compute ? VK_FORMAT_B8G8R8A8_UNORM : o->platform.requirements.format;
    if (fill(context, t->target, staging_format, t->mapped, batch->bytes) != (int64_t)batch->bytes)
        return retire_error(o, VK_ERROR_UNKNOWN);
    uint64_t filled = monotonic_ns();
    record_interval(o, &o->upload_timing.fill_ns, started, filled);
    if (t->compute) memcpy(t->mapped + t->capacity, &meta, sizeof(meta));
    VkResult result = evnc_live_texture_flush(t, batch->bytes);
    if (result != VK_SUCCESS) return retire_error(o, result);
    record_interval(o, &o->upload_timing.flush_ns, filled, monotonic_ns());
    return EVNC_LIVE_OK;
}

static enum evnc_vk_live_result draw(struct evnc_vk_live_wsi *o, uint32_t rgba,
        const struct evnc_vk_upload *final, const struct evnc_vk_upload_batch *batch,
        evnc_vk_fill_staging fill, void *context) {
    const bool uploading = final != NULL || batch != NULL;
    const bool staged = batch && !fill && !context;
    if (o && o->final_staged.count && !staged) return EVNC_LIVE_INVALID;
    if (batch) {
        if (final || !o || !o->textured || (!staged && (!fill || !context))
                || !evnc_live_texture_check_batch(&o->texture, batch)
                || batch->bytes != o->texture.batch_remaining) return EVNC_LIVE_INVALID;
        if (staged && (!transfer_matches(&o->final_staged, &o->texture, batch) ||
                o->final_grid.width != batch->grid.width || o->final_grid.height != batch->grid.height ||
                o->final_grid.phase != batch->grid.phase)) return EVNC_LIVE_INVALID;
        /* Seed geometry is independently checked by check_batch, and the
         * exact remaining byte count proves that all rows end at height. */
    } else if (final) {
        if (!o || !o->textured || !evnc_live_texture_check(&o->texture, final)
                || (o->texture.seed && final->height != o->platform.surface.height - o->texture.next_row))
            return EVNC_LIVE_INVALID;
    } else if (o && o->textured && (o->arena ? !o->direct_version :
            !o->texture.valid || o->texture.transaction)) return EVNC_LIVE_INVALID;
    enum evnc_vk_live_result ready = evnc_vk_live_poll(o);
    if (ready != EVNC_LIVE_OK) return ready;
    struct evnc_wsi_resources *r = &o->r;
    ready = acquire_image(o);
    if (ready != EVNC_LIVE_OK) return ready;
    struct evnc_wsi_slot *s = &r->slots[o->index];
    if (s->pending) return EVNC_LIVE_BUSY;
    /* Legacy combined callers fill only after acquire; the split worker
     * owns already-flushed immutable bytes across BUSY/acquire retries. */
    uint64_t record_started = 0, record_cpu = 0;
    if (uploading) {
        if (!staged) {
            ready = batch ? stage_batch(o, batch, fill, context) : stage_upload(o, final, fill, context);
            if (ready == EVNC_LIVE_INVALID) return retire_error(o, VK_ERROR_UNKNOWN);
            if (ready != EVNC_LIVE_OK) return ready;
        }
        record_cpu = thread_cpu_ns();
        record_started = monotonic_ns();
#ifdef EVNC_LIVE_TEST
        o->next_readback_y = 0;
        o->readback_pending = false;
#endif
    }
    /* Acquired semaphore provides device dependency; no CPU fence wait here. */
    VkResult result;
#define RECORD(call) do {result = (call); if (result != VK_SUCCESS) return retire_error(o, result);} while (0)
    VkCommandBuffer commands[3] = {VK_NULL_HANDLE, VK_NULL_HANDLE, VK_NULL_HANDLE};
    uint32_t command_count = 0;
    if (o->texture.compute || o->arena) {
        /* No reset/begin/record/end of upload or graphics commands here.
         * The acquired semaphore gates color output, and the immutable
         * compute command's image barrier orders fragment sampling. */
        RECORD(r->reset_fences(r->device, 1, &r->submitted));
        RECORD(r->reset_fences(r->device, 1, &s->presented));
        uint64_t boundary = record_started;
        record_boundary(o, &o->upload_timing.record_reset_ns, &boundary);
        if (batch) commands[command_count++] =
            o->texture.compute_upload.commands[o->texture.layout != VK_IMAGE_LAYOUT_UNDEFINED];
        commands[command_count++] = o->compute_draws[o->index];
        record_boundary(o, &o->upload_timing.record_transfer_ns, &boundary);
#ifdef EVNC_LIVE_TEST
        if (!o->arena) {
        /* Only the test's band readback is dynamic. It follows exactly the
         * same immutable draw primary used by Android; no extra submit. */
        RECORD(r->reset_pool(r->device, r->pool, 0));
        const VkCommandBufferBeginInfo begin = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
        RECORD(r->begin(r->command, &begin));
        if (uploading) {
            const VkBufferMemoryBarrier reuse = {.sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
                .srcAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
                .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .buffer = o->platform.staging, .offset = 0, .size = VK_WHOLE_SIZE};
            o->texture.barrier(r->command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 1, &reuse, 0, NULL);
        }
        record_readback(o, r->images[o->index]);
        RECORD(r->end(r->command));
        commands[command_count++] = r->command;
        }
#endif
    } else {
        RECORD(r->reset_pool(r->device, r->pool, 0));
        RECORD(r->reset_fences(r->device, 1, &r->submitted));
        RECORD(r->reset_fences(r->device, 1, &s->presented));
        uint64_t boundary = record_started;
        record_boundary(o, &o->upload_timing.record_reset_ns, &boundary);
        const VkCommandBufferBeginInfo begin = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
        RECORD(r->begin(r->command, &begin));
        record_boundary(o, &o->upload_timing.record_begin_ns, &boundary);
        VkClearValue color = {.color = {.float32 = {
            (float)((rgba >> 24) & 255u) / 255.f, (float)((rgba >> 16) & 255u) / 255.f,
            (float)((rgba >> 8) & 255u) / 255.f, (float)(rgba & 255u) / 255.f}}};
        const VkRenderPassBeginInfo pass = {.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .renderPass = r->renderpass, .framebuffer = s->framebuffer, .renderArea = {{0, 0}, r->extent},
            .clearValueCount = 1, .pClearValues = &color};
        commands[0] = r->command;
        command_count = 1;
        /* A redraw without uploads has no transfer geometry. In particular,
         * partial readback/redraw must not erase the probationary shape. */
        struct transfer_cache *cache = batch ? select_transfer(o, batch, true) : NULL;
        if (cache) {
            /* Same submit, same queue, same fence. The cached primary ends with
             * TRANSFER_WRITE -> FRAGMENT_SHADER_READ, whose second scope includes
             * later commands in submission order, including the draw primary.
             * Avoid executing/expanding a transfer secondary on the host. */
            RECORD(cached_transfer(o, cache, batch, true, &commands[0]));
            commands[1] = r->command;
            command_count = 2;
        } else {
            if (batch) evnc_live_texture_record_batch(&o->texture, r->command, batch);
            else if (final) evnc_live_texture_record(&o->texture, r->command, final);
            if (o->textured) evnc_live_texture_record_sample(&o->texture, r->command, uploading);
        }
        record_boundary(o, &o->upload_timing.record_transfer_ns, &boundary);
        r->begin_pass(r->command, &pass, o->textured ? VK_SUBPASS_CONTENTS_SECONDARY_COMMAND_BUFFERS : VK_SUBPASS_CONTENTS_INLINE);
        if (o->textured) o->execute(r->command, 1, &o->draw_command);
        r->end_pass(r->command);
#ifdef EVNC_LIVE_TEST
        if (uploading) {
            /* The diagnostic readback reuses the upload buffer. Order the copy's
             * buffer reads before the readback writes; not present in Android. */
            const VkBufferMemoryBarrier reuse = {.sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
                .srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .buffer = o->platform.staging, .offset = 0, .size = VK_WHOLE_SIZE};
            o->texture.barrier(r->command, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, 0, NULL, 1, &reuse, 0, NULL);
        }
        if (o->textured) record_readback(o, r->images[o->index]);
#endif
        record_boundary(o, &o->upload_timing.record_draw_ns, &boundary);
        RECORD(r->end(r->command));
        record_boundary(o, &o->upload_timing.record_end_ns, &boundary);
    }
    if (uploading) record_interval(o, &o->upload_timing.record_cpu_ns, record_cpu, thread_cpu_ns());
#undef RECORD
    const VkPipelineStageFlags stage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    const VkSubmitInfo submit = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .waitSemaphoreCount = 1, .pWaitSemaphores = &r->acquired, .pWaitDstStageMask = &stage,
        .commandBufferCount = command_count, .pCommandBuffers = commands,
        .signalSemaphoreCount = 1, .pSignalSemaphores = &s->rendered};
    uint64_t recorded = uploading ? monotonic_ns() : 0;
    result = r->submit(o->platform.surface.queue, 1, &submit, r->submitted);
    if (result != VK_SUCCESS) {
        if (allocation_failure(result)) return retire_error(o, result);
        /* Unknown submission outcome: do not release the version unless
         * the submitted fence later signals (or Vulkan reports true loss). */
        o->flight = true;
        return blocked(o, result);
    }
    o->final_staged.count = 0;
    o->flight = true; ++o->stats.submitted;
    if (uploading) {
        record_interval(o, &o->upload_timing.record_ns, record_started, recorded);
        record_interval(o, &o->upload_timing.submit_ns, recorded, monotonic_ns());
        ++o->upload_timing.chunks;
        if (o->texture.compute) {
            ++o->upload_timing.compute_chunks;
            ++o->upload_timing.compute_fixed_draws;
        }
        o->upload_timing.fused = 1;
        if (batch) evnc_live_texture_uploaded_batch(&o->texture, batch);
        else evnc_live_texture_uploaded(&o->texture, final);
        /* Preconditions above prove complete seed coverage; a planned delta
         * is certified separately by the caller's exact immutable lease. */
        if (!evnc_live_texture_commit(&o->texture)) return blocked(o, VK_ERROR_UNKNOWN);
    }
    if (o->textured && !o->texture.compute && !o->arena) o->texture.layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    const VkSwapchainPresentFenceInfoEXT fence = {.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_PRESENT_FENCE_INFO_EXT,
        .swapchainCount = 1, .pFences = &s->presented};
    const VkPresentInfoKHR present = {.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR, .pNext = &fence,
        .waitSemaphoreCount = 1, .pWaitSemaphores = &s->rendered,
        .swapchainCount = 1, .pSwapchains = &r->swapchain, .pImageIndices = &o->index};
    result = r->present(o->platform.surface.queue, &present);
    if (!presentation_may_have_queued(result)) {
        /* Allocation failures leave the image acquired. After graphics
         * retires, release it without ever reusing the signal semaphore. */
        if (allocation_failure(result)) return retire_error(o, result);
        return blocked(o, result);
    }
    s->pending = true; o->held = false;
    if (result != VK_SUCCESS && result != VK_SUBOPTIMAL_KHR) return retire_error(o, result);
    ++o->stats.presents;
    if (o->textured) o->submitted_version = o->arena ? o->direct_version : o->texture.committed;
#ifdef EVNC_LIVE_TEST
    if (o->textured && !o->arena) o->readback_pending = true;
#endif
    if (result == VK_SUBOPTIMAL_KHR) return retire_error(o, result);
    return EVNC_LIVE_OK;
}
enum evnc_vk_live_result evnc_vk_live_direct_draw(struct evnc_vk_live_wsi *o, uint64_t target) {
    if (!o || !o->arena || !target || o->flight) return EVNC_LIVE_INVALID;
    uint64_t previous = o->direct_version;
    o->direct_version = target;
    enum evnc_vk_live_result result = draw(o, 0, NULL, NULL, NULL, NULL);
    if (result != EVNC_LIVE_OK) o->direct_version = previous;
    return result;
}
enum evnc_vk_live_result evnc_vk_live_frame(struct evnc_vk_live_wsi *o, uint32_t rgba) {
    if (o && o->arena) return EVNC_LIVE_INVALID;
    return draw(o, rgba, NULL, NULL, NULL, NULL);
}
enum evnc_vk_live_result evnc_vk_live_finish_fill(struct evnc_vk_live_wsi *o,
        uint32_t x, uint32_t y, uint32_t width, uint32_t height, evnc_vk_fill_staging fill, void *context) {
    uint64_t row = (uint64_t)width * 4;
    if (!fill || !context || !row || row > SIZE_MAX || !height || height > SIZE_MAX / row)
        return EVNC_LIVE_INVALID;
    const struct evnc_vk_upload region = {.x = x, .y = y, .width = width, .height = height,
        .stride = (size_t)row, .length = (size_t)(row * height)};
    return draw(o, 0, &region, NULL, fill, context);
}
enum evnc_vk_live_result evnc_vk_live_finish_batch_fill(struct evnc_vk_live_wsi *o,
        const struct evnc_vk_upload_batch *batch, evnc_vk_fill_staging fill, void *context) {
    if (!batch) return EVNC_LIVE_INVALID;
#ifdef EVNC_LIVE_TEST
    if (o && o->test_busy_batches) {--o->test_busy_batches; return EVNC_LIVE_BUSY;}
#endif
    return draw(o, 0, NULL, batch, fill, context);
}
enum evnc_vk_live_result evnc_vk_live_prepare_final_batch(struct evnc_vk_live_wsi *o,
        const struct evnc_vk_upload_batch *batch, evnc_vk_fill_staging fill, void *context) {
    if (!o || !batch || !fill || !context || !o->textured || o->arena || o->final_staged.count ||
            !evnc_live_texture_check_batch(&o->texture, batch) ||
            batch->bytes != o->texture.batch_remaining) return EVNC_LIVE_INVALID;
    enum evnc_vk_live_result ready = evnc_vk_live_poll(o);
    if (ready != EVNC_LIVE_OK) return ready;
    if (o->held) return EVNC_LIVE_BUSY;
    ready = stage_batch(o, batch, fill, context);
    if (ready == EVNC_LIVE_OK) {
        transfer_remember(&o->final_staged, &o->texture, batch);
        o->final_grid = batch->grid;
    }
    return ready;
}
enum evnc_vk_live_result evnc_vk_live_submit_final_batch(struct evnc_vk_live_wsi *o,
        const struct evnc_vk_upload_batch *batch) {
    if (!batch) return EVNC_LIVE_INVALID;
#ifdef EVNC_LIVE_TEST
    if (o && o->test_busy_batches) {--o->test_busy_batches; return EVNC_LIVE_BUSY;}
#endif
    return draw(o, 0, NULL, batch, NULL, NULL);
}
bool evnc_vk_live_surface_changed(const struct evnc_vk_live_wsi *o) {
    if (!o || o->device_lost || o->blocked) return false;
    VkResult cause = o->stats.vk_result;
    return cause == VK_ERROR_OUT_OF_DATE_KHR || cause == VK_ERROR_SURFACE_LOST_KHR ||
           cause == VK_SUBOPTIMAL_KHR || cause == VK_ERROR_FULL_SCREEN_EXCLUSIVE_MODE_LOST_EXT;
}
bool evnc_vk_live_graphics_released(const struct evnc_vk_live_wsi *o) {
    return o && (o->device_lost || !o->flight);
}
void evnc_vk_live_retire(struct evnc_vk_live_wsi *o) {
    if (o) o->accepting = false;
}
enum evnc_vk_live_result evnc_vk_live_close(struct evnc_vk_live_wsi **owner) {
    if (!owner || !*owner) return EVNC_LIVE_INVALID;
    struct evnc_vk_live_wsi *o = *owner;
    if (o->accepting) return EVNC_LIVE_INVALID;
    enum evnc_vk_live_result result = evnc_vk_live_poll(o);
    if (result != EVNC_LIVE_RETIRED) return result;
    if (o->arena) evnc_uvpp_surface_lock();
    o->r.destroy_fence(o->r.device, o->acquire_done, NULL);
    destroy_static_draw(o);
    evnc_live_texture_destroy(&o->texture);
    evnc_wsi_resources_destroy(&o->r);
    close_platform(o);
    if (o->arena) evnc_uvpp_surface_unlock();
    if (o->release_window) o->release_window(o->window);
    free(o); *owner = NULL;
    atomic_store(&occupied, false);
    return EVNC_LIVE_OK;
}
void evnc_vk_live_stats(const struct evnc_vk_live_wsi *o, struct evnc_vk_live_stats *stats) {
    if (!stats) return;
    memset(stats, 0, sizeof(*stats));
    if (!o) return;
    *stats = o->stats;
    stats->in_flight = o->flight; stats->held_image = o->held;
    stats->accepting = o->accepting; stats->blocked = o->blocked;
    for (uint32_t i = 0; i < o->r.count; ++i) stats->pending += o->r.slots[i].pending;
}
#ifdef EVNC_LIVE_TEST
static const VkFence fake_graphics = (VkFence)(uintptr_t)1;
static VkResult fake_graphics_status, fake_present_status;
static unsigned fake_graphics_queries, fake_wsi_queries;
static VKAPI_ATTR VkResult VKAPI_CALL fake_status(VkDevice unused, VkFence fence) {
    (void)unused;
    if (fence == fake_graphics) {
        ++fake_graphics_queries;
        return fake_graphics_status;
    }
    ++fake_wsi_queries;
    return fake_present_status;
}
int evnc_vk_live_test_retirement(void) {
    if (!presentation_may_have_queued(VK_ERROR_OUT_OF_DATE_KHR) ||
        !presentation_may_have_queued(VK_ERROR_SURFACE_LOST_KHR) ||
        presentation_may_have_queued(VK_ERROR_OUT_OF_DEVICE_MEMORY)) return 1;
    struct evnc_vk_live_wsi o = {0};
    o.accepting = true;
    o.flight = true;
    o.r.submitted = fake_graphics;
    o.r.count = 1;
    o.r.slots[0].presented = (VkFence)(uintptr_t)2;
    o.r.slots[0].pending = true;
    o.r.fence_status = fake_status;
    fake_graphics_status = VK_NOT_READY;
    fake_present_status = VK_ERROR_OUT_OF_HOST_MEMORY;
    if (retire_error(&o, VK_ERROR_OUT_OF_DATE_KHR) != EVNC_LIVE_RETIRED ||
        evnc_vk_live_poll(&o) != EVNC_LIVE_BUSY || evnc_vk_live_graphics_released(&o) ||
        !evnc_vk_live_surface_changed(&o)) return 2;
    fake_graphics_status = VK_SUCCESS;
    if (evnc_vk_live_poll(&o) != EVNC_LIVE_BUSY || !evnc_vk_live_graphics_released(&o)) return 3;
    fake_present_status = VK_SUCCESS;
    if (evnc_vk_live_poll(&o) != EVNC_LIVE_RETIRED || o.stats.retired != 1) return 4;
    o.flight = true;
    fake_graphics_status = VK_NOT_READY;
    if (blocked(&o, VK_ERROR_UNKNOWN) != EVNC_LIVE_BLOCKED ||
        evnc_vk_live_poll(&o) != EVNC_LIVE_BUSY || evnc_vk_live_surface_changed(&o)) return 5;
    fake_graphics_status = VK_SUCCESS;
    if (evnc_vk_live_poll(&o) != EVNC_LIVE_BLOCKED || !evnc_vk_live_graphics_released(&o)) return 6;
    o.flight = true;
    fake_graphics_status = VK_ERROR_DEVICE_LOST;
    if (evnc_vk_live_poll(&o) != EVNC_LIVE_RETIRED || !evnc_vk_live_graphics_released(&o) ||
        evnc_vk_live_surface_changed(&o)) return 7;
    struct evnc_uvpp_arena arena = {0};
    struct evnc_vk_live_wsi direct = {0};
    direct.arena = &arena;
    direct.accepting = direct.flight = direct.acquire_pending = true;
    direct.r.submitted = fake_graphics;
    direct.r.count = 1;
    direct.r.slots[0].pending = true;
    direct.r.slots[0].presented = (VkFence)(uintptr_t)2;
    direct.acquire_done = (VkFence)(uintptr_t)3;
    direct.r.fence_status = fake_status;
    fake_graphics_status = fake_present_status = VK_NOT_READY;
    fake_graphics_queries = fake_wsi_queries = 0;
    if (evnc_vk_live_poll(&direct) != EVNC_LIVE_BUSY || fake_graphics_queries != 1 ||
        fake_wsi_queries != 2) return 8;
    fake_graphics_queries = fake_wsi_queries = 0;
    if (evnc_vk_live_poll_direct_completion(&direct) != EVNC_LIVE_BUSY ||
        fake_graphics_queries != 1 || fake_wsi_queries != 0 ||
        evnc_vk_live_graphics_released(&direct)) return 9;
    fake_graphics_status = VK_SUCCESS;
    if (evnc_vk_live_poll_direct_completion(&direct) != EVNC_LIVE_BUSY ||
        fake_graphics_queries != 2 || fake_wsi_queries != 2 ||
        !evnc_vk_live_graphics_released(&direct)) return 10;
    fake_present_status = VK_SUCCESS;
    if (evnc_vk_live_poll_direct_completion(&direct) != EVNC_LIVE_OK ||
        fake_graphics_queries != 2 || fake_wsi_queries != 4 || direct.stats.retired != 1) return 11;
    direct.flight = true;
    direct.r.slots[0].pending = true;
    fake_graphics_status = VK_ERROR_UNKNOWN;
    if (evnc_vk_live_poll_direct_completion(&direct) != EVNC_LIVE_BUSY ||
        fake_graphics_queries != 3 || fake_wsi_queries != 5 || direct.accepting ||
        evnc_vk_live_graphics_released(&direct)) return 12;
    fake_graphics_status = VK_ERROR_DEVICE_LOST;
    if (evnc_vk_live_poll_direct_completion(&direct) != EVNC_LIVE_RETIRED ||
        fake_graphics_queries != 4 || fake_wsi_queries != 5 ||
        !evnc_vk_live_graphics_released(&direct) || !atomic_load(&arena.lost)) return 13;
    return 0;
}
enum evnc_vk_live_result evnc_vk_live_test_acquire(struct evnc_vk_live_wsi *o) {
    enum evnc_vk_live_result ready = evnc_vk_live_poll(o);
    return ready == EVNC_LIVE_OK ? acquire_image(o) : ready;
}
#endif

static enum evnc_vk_live_result texture_ready(struct evnc_vk_live_wsi *o) {
    if (!o || !o->textured || o->final_staged.count) return EVNC_LIVE_INVALID;
    enum evnc_vk_live_result status = evnc_vk_live_poll(o);
    if (status != EVNC_LIVE_OK) return status;
    return o->held ? EVNC_LIVE_BUSY : EVNC_LIVE_OK;
}
enum evnc_vk_live_result evnc_vk_live_begin(struct evnc_vk_live_wsi *o, uint64_t base, uint64_t target, uint32_t seed) {
    enum evnc_vk_live_result ready = texture_ready(o);
    if (ready != EVNC_LIVE_OK) return ready;
    if (o->texture.compute || seed > 1 || !evnc_live_texture_begin(&o->texture, base, target, seed != 0)) return EVNC_LIVE_INVALID;
    o->upload_timing = (struct evnc_vk_upload_timing){.valid = 1};
    return EVNC_LIVE_OK;
}
/* Shared submission path after staging was successfully filled/flushed.
 * No BUSY return is permitted after the trusted copy cursor advances. */
static enum evnc_vk_live_result submit_upload(struct evnc_vk_live_wsi *o,
        const struct evnc_vk_upload *u, const struct evnc_vk_upload_batch *batch) {
    struct evnc_live_texture *t = &o->texture;
    struct evnc_wsi_resources *r = &o->r;
    uint64_t cpu = thread_cpu_ns();
    uint64_t flushed = monotonic_ns(), boundary = flushed;
    struct transfer_cache *cache = t->compute ? NULL : select_transfer(o, batch, false);
    VkCommandBuffer command = r->command;
    VkResult result;
#define RECORD(call) do {result = (call); if (result != VK_SUCCESS) return retire_error(o, result);} while (0)
    if (!cache && !t->compute) RECORD(r->reset_pool(r->device, r->pool, 0));
    RECORD(r->reset_fences(r->device, 1, &r->submitted));
    record_boundary(o, &o->upload_timing.record_reset_ns, &boundary);
    if (t->compute) {
        command = t->compute_upload.commands[t->layout != VK_IMAGE_LAYOUT_UNDEFINED];
        record_boundary(o, &o->upload_timing.record_transfer_ns, &boundary);
    } else if (cache) {
        RECORD(cached_transfer(o, cache, batch, false, &command));
        record_boundary(o, &o->upload_timing.record_transfer_ns, &boundary);
    } else {
        const VkCommandBufferBeginInfo begin = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
        RECORD(r->begin(r->command, &begin));
        record_boundary(o, &o->upload_timing.record_begin_ns, &boundary);
        if (batch) evnc_live_texture_record_batch(t, r->command, batch);
        else evnc_live_texture_record(t, r->command, u);
        record_boundary(o, &o->upload_timing.record_transfer_ns, &boundary);
        RECORD(r->end(r->command));
    }
    record_boundary(o, &o->upload_timing.record_end_ns, &boundary);
    record_interval(o, &o->upload_timing.record_cpu_ns, cpu, thread_cpu_ns());
#undef RECORD
    uint64_t recorded = monotonic_ns();
    record_interval(o, &o->upload_timing.record_ns, flushed, recorded);
    const VkSubmitInfo submit = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount = 1, .pCommandBuffers = &command};
    result = r->submit(o->platform.surface.queue, 1, &submit, r->submitted);
    if (result != VK_SUCCESS) {
        if (allocation_failure(result)) return retire_error(o, result);
        o->flight = true;
        return blocked(o, result);
    }
    uint64_t submitted = monotonic_ns();
    record_interval(o, &o->upload_timing.submit_ns, recorded, submitted);
    o->upload_submitted_at = submitted;
    o->upload_pending = true;
    ++o->upload_timing.chunks;
    if (t->compute) ++o->upload_timing.compute_chunks;
    o->flight = true;
    if (batch) evnc_live_texture_uploaded_batch(t, batch);
    else evnc_live_texture_uploaded(t, u);
    return EVNC_LIVE_OK;
}
static enum evnc_vk_live_result upload(struct evnc_vk_live_wsi *o, const struct evnc_vk_upload *u,
        evnc_vk_fill_staging fill, void *context) {
    enum evnc_vk_live_result ready = texture_ready(o);
    if (ready != EVNC_LIVE_OK) return ready;
    if (!evnc_live_texture_check(&o->texture, u) || (!fill && !u->pixels)) return EVNC_LIVE_INVALID;
#ifdef EVNC_LIVE_TEST
    o->readback_pending = false;
#endif
    ready = stage_upload(o, u, fill, context);
    return ready == EVNC_LIVE_OK ? submit_upload(o, u, NULL) : ready;
}
enum evnc_vk_live_result evnc_vk_live_begin_batch(struct evnc_vk_live_wsi *o,
        uint64_t base, uint64_t target, uint32_t seed, uint64_t bytes) {
    enum evnc_vk_live_result ready = texture_ready(o);
    if (ready != EVNC_LIVE_OK) return ready;
    if (seed > 1 || !evnc_live_texture_begin_batch(&o->texture, base, target, seed != 0, bytes))
        return EVNC_LIVE_INVALID;
    o->upload_timing = (struct evnc_vk_upload_timing){.valid = 1};
    return EVNC_LIVE_OK;
}
enum evnc_vk_live_result evnc_vk_live_upload_batch_fill(struct evnc_vk_live_wsi *o,
        const struct evnc_vk_upload_batch *batch, evnc_vk_fill_staging fill, void *context) {
#ifdef EVNC_LIVE_TEST
    if (o && o->test_busy_batches) {--o->test_busy_batches; return EVNC_LIVE_BUSY;}
#endif
    enum evnc_vk_live_result ready = texture_ready(o);
    if (ready != EVNC_LIVE_OK) return ready;
    struct evnc_live_texture *t = &o->texture;
    if (!fill || !context || !evnc_live_texture_check_batch(t, batch)) return EVNC_LIVE_INVALID;
#ifdef EVNC_LIVE_TEST
    o->readback_pending = false;
#endif
    ready = stage_batch(o, batch, fill, context);
    return ready == EVNC_LIVE_OK ? submit_upload(o, NULL, batch) : ready;
}
enum evnc_vk_live_result evnc_vk_live_upload(struct evnc_vk_live_wsi *o, const struct evnc_vk_upload *u) {
    return upload(o, u, NULL, NULL);
}
enum evnc_vk_live_result evnc_vk_live_upload_fill(struct evnc_vk_live_wsi *o,
        uint32_t x, uint32_t y, uint32_t width, uint32_t height, evnc_vk_fill_staging fill, void *context) {
    uint64_t row = (uint64_t)width * 4;
    if (!fill || !context || !row || row > SIZE_MAX || !height || height > SIZE_MAX / row)
        return EVNC_LIVE_INVALID;
    const struct evnc_vk_upload region = {.x = x, .y = y, .width = width, .height = height,
        .stride = (size_t)row, .length = (size_t)(row * height)};
    return upload(o, &region, fill, context);
}
enum evnc_vk_live_result evnc_vk_live_commit(struct evnc_vk_live_wsi *o) {
    enum evnc_vk_live_result ready = texture_ready(o);
    if (ready != EVNC_LIVE_OK) return ready;
    if (!evnc_live_texture_commit(&o->texture)) return EVNC_LIVE_INVALID;
#ifdef EVNC_LIVE_TEST
    o->next_readback_y = 0;
#endif
    return EVNC_LIVE_OK;
}
enum evnc_vk_live_result evnc_vk_live_abort(struct evnc_vk_live_wsi *o) {
    enum evnc_vk_live_result ready = texture_ready(o);
    if (ready != EVNC_LIVE_OK) return ready;
    if (!o->texture.transaction) return EVNC_LIVE_INVALID;
    evnc_live_texture_abort(&o->texture);
    return EVNC_LIVE_OK;
}
void evnc_vk_live_upload_timing(const struct evnc_vk_live_wsi *o, struct evnc_vk_upload_timing *timing) {
    if (!timing) return;
    memset(timing, 0, sizeof(*timing));
    if (!o || !o->textured || o->texture.transaction || !o->texture.valid
            || o->upload_pending || o->upload_timing.chunks != o->upload_timing.fences + o->upload_timing.fused) return;
    *timing = o->upload_timing;
    timing->transfer_api = o->texture.transfer_api;
}
bool evnc_vk_live_submission_pending(const struct evnc_vk_live_wsi *o) {
    return o && o->flight;
}
bool evnc_vk_live_is_compute(const struct evnc_vk_live_wsi *o) {
    return o && o->textured && o->texture.compute;
}
void evnc_vk_live_geometry(const struct evnc_vk_live_wsi *o, struct evnc_vk_live_geometry *geometry) {
    if (!geometry) return;
    memset(geometry, 0, sizeof(*geometry));
    if (!o || !o->textured) return;
    *geometry = (struct evnc_vk_live_geometry){
        .texture_width = o->platform.surface.width, .texture_height = o->platform.surface.height,
        .surface_width = o->r.surface_extent.width, .surface_height = o->r.surface_extent.height,
        .swapchain_width = o->r.extent.width, .swapchain_height = o->r.extent.height,
        .current_transform = o->r.current_transform, .pre_transform = o->r.pre_transform,
        .shader_transform = o->r.texture_transform
    };
}
void evnc_vk_live_texture_stats(const struct evnc_vk_live_wsi *o, struct evnc_vk_texture_stats *stats) {
    if (!stats) return;
    memset(stats, 0, sizeof(*stats));
    if (!o || !o->textured) return;
    const struct evnc_live_texture *t = &o->texture;
    *stats = (struct evnc_vk_texture_stats){.committed_version = o->arena ? o->direct_version : t->committed,
        .submitted_version = o->submitted_version, .uploaded_bytes = t->uploaded_bytes,
        .image_bytes = o->platform.requirements.image_bytes, .staging_bytes = o->platform.requirements.staging_bytes,
        .format = o->platform.requirements.format, .valid = o->arena ? o->direct_version != 0 : t->valid && !t->transaction,
        .transaction = t->transaction};
}

#ifdef EVNC_LIVE_TEST
void evnc_vk_live_test_busy_batches(struct evnc_vk_live_wsi *o, uint32_t count) {
    if (o) o->test_busy_batches=count;
}
VkImageLayout evnc_vk_live_test_texture_layout(const struct evnc_vk_live_wsi *o) {
    return o && o->textured ? o->texture.layout : VK_IMAGE_LAYOUT_UNDEFINED;
}
/* Readback data is valid until next GPU/host write to staging. Diagnostic
 * caller must consume it immediately before any other owner operation. */
enum evnc_vk_live_result evnc_vk_live_test_readback(struct evnc_vk_live_wsi *o,
        const uint8_t **pixels, uint32_t *y, uint32_t *height, uint32_t *format) {
    if (!o || !o->textured || !pixels || !y || !height || !format || !o->readback_pending)
        return EVNC_LIVE_INVALID;
    enum evnc_vk_live_result ready = evnc_vk_live_poll(o);
    if (ready != EVNC_LIVE_OK) return ready;
    const VkMappedMemoryRange range = {.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
        .memory = o->texture.staging_memory, .offset = 0, .size = VK_WHOLE_SIZE};
    VkResult result = o->texture.invalidate(o->r.device, 1, &range);
    if (result != VK_SUCCESS) return retire_error(o, result);
    *pixels = o->texture.mapped; *y = o->readback_y; *height = o->readback_height; *format = o->r.format;
    o->readback_pending = false;
    return EVNC_LIVE_OK;
}
#endif
