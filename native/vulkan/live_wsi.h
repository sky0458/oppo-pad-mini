/* SPDX-License-Identifier: MIT */
#ifndef EVNC_VULKAN_LIVE_WSI_H
#define EVNC_VULKAN_LIVE_WSI_H
#include "wsi.h"

/* Worker-confined, process-wide single active or retiring owner. No calls
 * on UI/input/reader threads. Native handle is never freed by a timeout.
 * Call close only after retire; BUSY/BLOCKED leave the handle owned.
 */
struct evnc_vk_live_wsi;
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
enum evnc_vk_status evnc_vk_live_open(uint32_t width, uint32_t height,
        const char *extension, evnc_vk_create_surface create, void *platform,
        evnc_vk_release_platform release_platform, struct evnc_vk_live_wsi **out, int32_t *vk_result);
enum evnc_vk_live_result evnc_vk_live_frame(struct evnc_vk_live_wsi *, uint32_t rgba);
enum evnc_vk_live_result evnc_vk_live_poll(struct evnc_vk_live_wsi *);
void evnc_vk_live_retire(struct evnc_vk_live_wsi *);
enum evnc_vk_live_result evnc_vk_live_close(struct evnc_vk_live_wsi **);
void evnc_vk_live_stats(const struct evnc_vk_live_wsi *, struct evnc_vk_live_stats *);
/* Hold an acquired image without submitting; test the real cancel/release
 * path. Not exported in the future production build. */
#ifdef EVNC_LIVE_TEST
enum evnc_vk_live_result evnc_vk_live_test_acquire(struct evnc_vk_live_wsi *);
#endif
#endif
