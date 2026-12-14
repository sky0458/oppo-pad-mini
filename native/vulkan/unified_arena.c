/* SPDX-License-Identifier: MIT
 * One persistently mapped allocation: canonical slots, three index tables,
 * and bounded coefficient input. No image, staging buffer or second pixel pool.
 */
#include "unified_arena.h"
#include "unified_decode.h"
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

static pthread_mutex_t admission = PTHREAD_MUTEX_INITIALIZER;
static struct evnc_uvpp_arena *active;
/* Only cold Surface construction/destruction and final Store drop take this
 * lock. Per-frame access is protected by the pinned Rust lease, not a mutex. */
static pthread_mutex_t attachment = PTHREAD_MUTEX_INITIALIZER;
void evnc_uvpp_surface_lock(void) { pthread_mutex_lock(&attachment); }
void evnc_uvpp_surface_unlock(void) { pthread_mutex_unlock(&attachment); }
static int32_t valid(void *owner) {
    struct evnc_uvpp_arena *a = owner;
    return a && !atomic_load(&a->lost) && !atomic_load(&a->detached);
}
void evnc_uvpp_lost(struct evnc_uvpp_arena *a) {
    if (a) atomic_store(&a->lost, true);
}
static void free_backing(struct evnc_uvpp_arena *a) {
    VkDevice d = a->device.surface.device;
    if (a->kernel) {
        evnc_uvpp_decode_close(a->kernel);
        free(a->kernel);
        a->kernel = NULL;
    }
    if (a->mapped) a->unmap(d, a->memory);
    if (a->buffer) a->destroy(d, a->buffer, NULL);
    if (a->memory) a->free_memory(d, a->memory, NULL);
    a->memory = VK_NULL_HANDLE;
    a->buffer = VK_NULL_HANDLE;
    a->mapped = a->jobs = a->tables = NULL;
}
static void destroy(struct evnc_uvpp_arena *a) {
    free_backing(a);
    evnc_vk_platform_close(&a->device);
    free(a);
}
struct evnc_uvpp_arena *evnc_uvpp_acquire(void) {
    pthread_mutex_lock(&admission);
    struct evnc_uvpp_arena *a = active;
    if (a) ++a->references;
    pthread_mutex_unlock(&admission);
    return a;
}
void evnc_uvpp_release(void *owner) {
    struct evnc_uvpp_arena *a = owner;
    if (!a) return;
    pthread_mutex_lock(&admission);
    if (--a->references == 0) {
        if (a->kernel && a->kernel->pending) {
            // A timeout does not prove external writes finished. Quarantine
            // the sole owner rather than free, reuse or admit another pool.
            a->references = 1;
            evnc_uvpp_lost(a);
            pthread_mutex_unlock(&admission);
            return;
        }
        if (active == a) active = NULL;
        // Do not admit another geometry until the physical allocation is gone.
        destroy(a);
    }
    pthread_mutex_unlock(&admission);
}

/* Only the last Arc<Mapping> calls this. Even a cancelled delivery retains
 * that Arc until its GPU submission fence has signalled. During a remote
 * resolution change the old WSI owner may outlive the Store: invalidate its
 * executable (never pending) primaries, release the old buffer now, and let
 * the worker drain its independent presentation fences before device close.
 * Local rotation/HDMI changes alone never drop the Store or enter this path. */
static void release_mapping(void *owner) {
    struct evnc_uvpp_arena *a = owner;
    if (!a) return;
    evnc_uvpp_surface_lock();
    pthread_mutex_lock(&admission);
    atomic_store(&a->detached, true);
    if (!a->kernel || !a->kernel->pending) {
        free_backing(a);
        if (active == a) active = NULL;
    }
    pthread_mutex_unlock(&admission);
    evnc_uvpp_surface_unlock();
    evnc_uvpp_release(a);
}

static uint32_t memory_type(const VkPhysicalDeviceMemoryProperties *mem, uint32_t mask,
        VkDeviceSize bytes) {
    uint32_t best = UINT32_MAX, rank = 0;
    for (uint32_t i = 0; i < mem->memoryTypeCount; ++i) {
        const VkMemoryType *type = &mem->memoryTypes[i];
        const VkMemoryPropertyFlags f = type->propertyFlags;
        if (!(mask & (1u << i)) || !(f & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)
                || (f & (VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT | VK_MEMORY_PROPERTY_PROTECTED_BIT))
                || mem->memoryHeaps[type->heapIndex].size < bytes) continue;
        // CPU decode includes substantial reads (COW, Match, CopyRect).
        uint32_t score = 1 + ((f & VK_MEMORY_PROPERTY_HOST_CACHED_BIT) ? 4 : 0)
            + ((f & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) ? 2 : 0)
            + ((f & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) ? 1 : 0);
        if (score > rank) { rank = score; best = i; }
    }
    return best;
}
static VkDeviceSize align_up(VkDeviceSize n, VkDeviceSize alignment) {
    return (n + alignment - 1) & ~(alignment - 1);
}
static enum evnc_vk_status allocate(struct evnc_uvpp_arena *a, uint64_t limit) {
    const struct evnc_vk_surface_context *s = &a->device.surface;
    VkDevice d = s->device;
#define LOAD(fn, name) PFN_##fn name = (PFN_##fn)s->get_device(d, #fn); if (!name) return EVNC_VK_MISSING_ENTRY
#define FIELD(fn, name) a->name = (PFN_##fn)s->get_device(d, #fn); if (!a->name) return EVNC_VK_MISSING_ENTRY
    LOAD(vkCreateBuffer, create);
    LOAD(vkGetBufferMemoryRequirements2, requirements);
    LOAD(vkAllocateMemory, alloc);
    LOAD(vkBindBufferMemory, bind);
    LOAD(vkMapMemory, map);
    FIELD(vkDestroyBuffer, destroy);
    FIELD(vkFreeMemory, free_memory);
    FIELD(vkUnmapMemory, unmap);
    FIELD(vkFlushMappedMemoryRanges, flush);
    FIELD(vkInvalidateMappedMemoryRanges, invalidate);
#undef LOAD
#undef FIELD
    PFN_vkGetPhysicalDeviceProperties props = (PFN_vkGetPhysicalDeviceProperties)
        s->get_instance(s->instance, "vkGetPhysicalDeviceProperties");
    PFN_vkGetPhysicalDeviceMemoryProperties types = (PFN_vkGetPhysicalDeviceMemoryProperties)
        s->get_instance(s->instance, "vkGetPhysicalDeviceMemoryProperties");
    if (!props || !types) return EVNC_VK_MISSING_ENTRY;
    VkPhysicalDeviceProperties p;
    VkPhysicalDeviceMemoryProperties mem;
    props(s->physical, &p);
    types(s->physical, &mem);
    a->atom = p.limits.nonCoherentAtomSize;
    VkDeviceSize alignment = p.limits.minStorageBufferOffsetAlignment;
    if (alignment < a->atom) alignment = a->atom;
    if (!a->atom || !alignment || UVPP_SLOT_BYTES % alignment ||
        p.limits.maxPerStageDescriptorStorageBuffers < 2) return EVNC_VK_MEMORY_TYPE_UNSUPPORTED;
    a->tiles = ((s->width + 63) / 64) * ((s->height + 31) / 32);
    a->pixel_bytes = (VkDeviceSize)a->tiles * UVPP_VERSIONS * UVPP_SLOT_BYTES;
    a->table_bytes = align_up((UVPP_HEADER + UVPP_VERSIONS * a->tiles) * 4u, alignment);
    a->job_offset = a->pixel_bytes + a->table_bytes;
    a->job_bytes = align_up((UVPP_JOB_BASE + UVPP_BATCH * UVPP_JOB_WORDS) * 4u, alignment);
    VkDeviceSize total = a->job_offset + a->job_bytes;
    if (total > limit || a->pixel_bytes > p.limits.maxStorageBufferRange
            || a->table_bytes > p.limits.maxStorageBufferRange || a->job_bytes > p.limits.maxStorageBufferRange)
        return EVNC_VK_BUDGET_REJECTED;
    VkBufferUsageFlags usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
#ifdef EVNC_UVPP_ORACLE
    // Offscreen readback into the disjoint coefficient tail, tests only.
    usage |= VK_BUFFER_USAGE_TRANSFER_DST_BIT;
#endif
    const VkBufferCreateInfo buffer = {.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = total, .usage = usage, .sharingMode = VK_SHARING_MODE_EXCLUSIVE};
    if (create(d, &buffer, NULL, &a->buffer) != VK_SUCCESS) return EVNC_VK_DRIVER_FAILURE;
    const VkBufferMemoryRequirementsInfo2 query = {.sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_REQUIREMENTS_INFO_2,
        .buffer = a->buffer};
    VkMemoryDedicatedRequirements dedicated = {.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS};
    VkMemoryRequirements2 req = {.sType = VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2, .pNext = &dedicated};
    requirements(d, &query, &req);
    a->allocation = req.memoryRequirements.size;
    if (a->allocation < total || a->allocation > limit || !req.memoryRequirements.alignment)
        return EVNC_VK_BUDGET_REJECTED;
    uint32_t index = memory_type(&mem, req.memoryRequirements.memoryTypeBits, a->allocation);
    if (index == UINT32_MAX) return EVNC_VK_MEMORY_TYPE_UNSUPPORTED;
    a->properties = mem.memoryTypes[index].propertyFlags;
    const VkMemoryDedicatedAllocateInfo target = {.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
        .buffer = a->buffer};
    const VkMemoryAllocateInfo info = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .pNext = (dedicated.requiresDedicatedAllocation || dedicated.prefersDedicatedAllocation) ? &target : NULL,
        .allocationSize = a->allocation, .memoryTypeIndex = index};
    void *pixels = NULL;
    if (alloc(d, &info, NULL, &a->memory) != VK_SUCCESS ||
        bind(d, a->buffer, a->memory, 0) != VK_SUCCESS ||
        map(d, a->memory, 0, VK_WHOLE_SIZE, 0, &pixels) != VK_SUCCESS) return EVNC_VK_DRIVER_FAILURE;
    a->mapped = pixels;
    if (!pixels || (uintptr_t)pixels % _Alignof(uint32_t)) return EVNC_VK_DRIVER_FAILURE;
    a->tables = a->mapped + a->pixel_bytes / 4;
    a->jobs = a->mapped + a->job_offset / 4;
    memset(pixels, 0, (size_t)total);
    return EVNC_VK_OK;
}

/* Called only by the ordered decoder. WSI owns queue 0; live compute
 * requires a separate queue from the same family. An offscreen trial owns
 * the device exclusively and may use queue 0. Never submit from both. */
static uint32_t *begin_batch(void *owner) {
    struct evnc_uvpp_arena *a = owner;
    if (!valid(a) || (!a->device.surface.decode_queue && a->device.destroy_surface)) return NULL;
    if (!a->kernel) {
        a->kernel = calloc(1,sizeof(*a->kernel));
        if (!a->kernel) return NULL;
        if (evnc_uvpp_decode_open(a->kernel,a) != VK_SUCCESS) return NULL;
    }
    return a->kernel->fence && !a->kernel->pending ? a->jobs : NULL;
}
static int32_t submit_batch(void *owner) {
    struct evnc_uvpp_arena *a = owner;
    if (!valid(a) || !a->kernel) return -1;
    return evnc_uvpp_decode_submit(a->kernel,UVPP_BATCH) == VK_SUCCESS ? 0 : -1;
}
static int32_t join_batch(void *owner) {
    struct evnc_uvpp_arena *a = owner;
    struct evnc_uvpp_decode *k = a->kernel;
    const struct evnc_vk_surface_context *s = &a->device.surface;
    if (!k || !k->pending) return -1;
    VkResult result = evnc_uvpp_decode_poll(k,true);
    if (result == VK_NOT_READY) {
        // One bounded completion after all disjoint CPU work and entropy
        // overlap. No per-tile waits, polling spin, copies or device idle.
        PFN_vkWaitForFences wait = (PFN_vkWaitForFences)s->get_device(s->device,"vkWaitForFences");
        result = wait ? wait(s->device,1,&k->fence,VK_TRUE,250000000ull) : VK_ERROR_UNKNOWN;
        if (result == VK_SUCCESS) result = evnc_uvpp_decode_poll(k,true);
    }
    if (result != VK_SUCCESS) {
        if (result == VK_ERROR_DEVICE_LOST) k->pending = false;
        evnc_uvpp_lost(a);
        return -1;
    }
    ++a->decoded_batches;
    return 0;
}

enum evnc_vk_status evnc_uvpp_open(uint32_t width, uint32_t height, uint64_t ceiling,
        const char *extension, struct evnc_uvpp_map *out) {
    if (!out || !width || !height || width > 16384 || height > 16384
            || (uint64_t)width * height > 16777216 || ceiling > 160u * 1024 * 1024)
        return EVNC_VK_INVALID_ARGUMENT;
    pthread_mutex_lock(&admission);
    if (active) { pthread_mutex_unlock(&admission); return EVNC_VK_ARENA_OCCUPIED; }
    struct evnc_uvpp_arena *a = calloc(1, sizeof(*a));
    int32_t result = 0;
    enum evnc_vk_status status = a ? evnc_vk_platform_open_detached(width, height, extension,
            &a->device, &result) : EVNC_VK_DRIVER_FAILURE;
    if (status == EVNC_VK_OK) status = allocate(a, ceiling);
    if (status == EVNC_VK_OK) {
        atomic_init(&a->lost, false);
        atomic_init(&a->detached, false);
        a->references = 1;
        active = a;
        const struct evnc_vk_surface_context *s = &a->device.surface;
        *out = (struct evnc_uvpp_map){
            .owner=a, .pixels=a->mapped, .tables=a->tables, .allocation=a->allocation,
            .release=release_mapping, .valid=valid,
            .device_key={s->vendor_id,s->device_id,s->driver_version},
            .begin_batch=begin_batch, .submit_batch=submit_batch, .join_batch=join_batch
        };
    } else if (a) destroy(a);
    pthread_mutex_unlock(&admission);
    return status;
}
#ifdef __ANDROID__
__attribute__((visibility("default")))
int32_t evnc_uvpp_map_v1(uint32_t width, uint32_t height, uint64_t ceiling, struct evnc_uvpp_map *out) {
    // A quarantined allocation must not silently turn into a second CPU
    // pixel pool. A normal unsupported probe, on the other hand, may fall back.
    enum evnc_vk_status status = evnc_uvpp_open(width, height, ceiling, "VK_KHR_android_surface", out);
    return status == EVNC_VK_ARENA_OCCUPIED ? -2 : (int32_t)status;
}
#endif

VkResult evnc_uvpp_cache(struct evnc_uvpp_arena *a, uint64_t offset, uint64_t bytes, bool invalidate) {
    if (!valid(a)) return VK_ERROR_DEVICE_LOST;
    if (!bytes || offset >= a->allocation || bytes > a->allocation - offset)
        return VK_ERROR_MEMORY_MAP_FAILED;
    if (a->properties & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) return VK_SUCCESS;
    uint64_t start = offset & ~(a->atom - 1);
    uint64_t end = align_up(offset + bytes, a->atom);
    const VkMappedMemoryRange range = {.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
        .memory = a->memory, .offset = start, .size = end >= a->allocation ? VK_WHOLE_SIZE : end - start};
    VkResult result = (invalidate ? a->invalidate : a->flush)(a->device.surface.device, 1, &range);
    if (result == VK_ERROR_DEVICE_LOST) evnc_uvpp_lost(a);
    return result;
}

enum { UVPP_FLUSH_BATCH = 64 };

static VkResult flush_publish(struct evnc_uvpp_arena *a, const VkMappedMemoryRange *ranges,
        uint32_t count) {
    if (!count) return VK_SUCCESS;
    VkResult r = a->flush(a->device.surface.device, count, ranges);
    if (r == VK_ERROR_DEVICE_LOST) evnc_uvpp_lost(a);
    return r;
}

static VkResult add_publish_range(struct evnc_uvpp_arena *a, VkMappedMemoryRange *ranges,
        uint32_t *count, VkDeviceSize offset, VkDeviceSize bytes) {
    ranges[(*count)++] = (VkMappedMemoryRange){.sType=VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
        .memory=a->memory, .offset=offset, .size=bytes == a->allocation - offset ? VK_WHOLE_SIZE : bytes};
    if (*count < UVPP_FLUSH_BATCH) return VK_SUCCESS;
    *count = 0;
    return flush_publish(a, ranges, UVPP_FLUSH_BATCH);
}

/* Called ONLY with a pinned, immutable table and the prior flight retired.
 * Coalesce disjoint visible slot runs; never flush mutable/draft atoms.
 * Queue submission performs the host->device domain operation. */
VkResult evnc_uvpp_publish(struct evnc_uvpp_arena *a, uint32_t table, uint32_t x, uint32_t y,
        uint32_t width, uint32_t height) {
    if (!valid(a)) return VK_ERROR_DEVICE_LOST;
    const struct evnc_vk_surface_context *s = &a->device.surface;
    if (table >= UVPP_VERSIONS || !width || !height || x >= s->width || y >= s->height ||
        width > s->width - x || height > s->height - y) return VK_ERROR_UNKNOWN;
    uint32_t *t = a->tables;
    t[0] = x; t[1] = y; t[2] = width; t[3] = height;
    t[4] = s->width; t[5] = (s->width + 63) / 64; t[6] = UVPP_HEADER + table * a->tiles;
    t[7] = UVPP_SLOT_BYTES / 4;
    const uint32_t *slots = t + t[6];
    const bool coherent = a->properties & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    const uint32_t x0 = x / 64, x1 = (x + width - 1) / 64;
    const uint32_t y0 = y / 32, y1 = (y + height - 1) / 32;
    VkMappedMemoryRange ranges[UVPP_FLUSH_BATCH];
    uint32_t used = 0, first = 0, count = 0;
    // The shader clamps even its bilinear taps to this crop. A slot's atom
    // alignment is guaranteed at allocation, so adjacent versions of other
    // tiles can remain writable while we flush only immutable sampled slots.
    for (uint32_t row = y0; row <= y1; ++row) {
        for (uint32_t col = x0; col <= x1; ++col) {
            const uint32_t tile = row * t[5] + col;
            const uint32_t slot = slots[tile];
            if (slot >= a->tiles * UVPP_VERSIONS || slot % a->tiles != tile) return VK_ERROR_UNKNOWN;
            if (coherent) continue;
            if (count && slot != first + count) {
                VkResult r = add_publish_range(a, ranges, &used, (VkDeviceSize)first * UVPP_SLOT_BYTES,
                        (VkDeviceSize)count * UVPP_SLOT_BYTES);
                if (r != VK_SUCCESS) return r;
                count = 0;
            }
            if (!count) first = slot;
            ++count;
        }
    }
    if (coherent) return VK_SUCCESS;
    if (count) {
        VkResult r = add_publish_range(a, ranges, &used, (VkDeviceSize)first * UVPP_SLOT_BYTES,
                (VkDeviceSize)count * UVPP_SLOT_BYTES);
        if (r != VK_SUCCESS) return r;
    }
    // Header and descriptors are prepared by this same presenter; neither
    // the packet decoder nor the coefficient worker writes these atoms.
    VkResult r = add_publish_range(a, ranges, &used, a->pixel_bytes, a->table_bytes);
    if (r != VK_SUCCESS) return r;
    return flush_publish(a, ranges, used);
}
