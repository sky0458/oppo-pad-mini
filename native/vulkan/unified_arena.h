/* SPDX-License-Identifier: MIT */
#ifndef EVNC_UNIFIED_ARENA_H
#define EVNC_UNIFIED_ARENA_H
#include "probe_internal.h"
#include <stdatomic.h>
#include <stdbool.h>
#define UVPP_SLOT_BYTES 8192u
#define UVPP_VERSIONS 3u
#define UVPP_HEADER 8u
#define UVPP_BATCH 256u
#define UVPP_JOB_WORDS 36u
#define UVPP_JOB_BASE 32u
struct evnc_uvpp_map {
    void *owner;
    uint32_t *pixels, *tables;
    uint64_t allocation;
    void (*release)(void *);
    int32_t (*valid)(void *);
    uint32_t device_key[3], trial;
    uint32_t *(*begin_batch)(void *);
    int32_t (*submit_batch)(void *);
    int32_t (*join_batch)(void *);
};
struct evnc_uvpp_arena {
    struct evnc_vk_platform device;
    VkBuffer buffer;
    VkDeviceMemory memory;
    VkDeviceSize pixel_bytes, table_bytes, job_offset, job_bytes, allocation, atom;
    VkMemoryPropertyFlags properties;
    uint32_t *mapped, *tables, *jobs;
    uint32_t tiles, references;
    struct evnc_uvpp_decode *kernel;
    uint64_t decoded_batches;
    atomic_bool lost, detached;
    PFN_vkDestroyBuffer destroy;
    PFN_vkFreeMemory free_memory;
    PFN_vkUnmapMemory unmap;
    PFN_vkFlushMappedMemoryRanges flush;
    PFN_vkInvalidateMappedMemoryRanges invalidate;
};
enum evnc_vk_status evnc_uvpp_open(uint32_t, uint32_t, uint64_t, const char *, struct evnc_uvpp_map *);
struct evnc_uvpp_arena *evnc_uvpp_acquire(void);
void evnc_uvpp_release(void *);
void evnc_uvpp_surface_lock(void);
void evnc_uvpp_surface_unlock(void);
void evnc_uvpp_lost(struct evnc_uvpp_arena *);
VkResult evnc_uvpp_publish(struct evnc_uvpp_arena *, uint32_t table, uint32_t x, uint32_t y,
    uint32_t width, uint32_t height);
VkResult evnc_uvpp_cache(struct evnc_uvpp_arena *, uint64_t offset, uint64_t bytes, bool invalidate);
#endif
