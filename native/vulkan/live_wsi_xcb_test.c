/* SPDX-License-Identifier: MIT */
#define _POSIX_C_SOURCE 200809L
#define VK_USE_PLATFORM_XCB_KHR
#include <xcb/xcb.h>
#include "live_wsi.h"
#include <stdio.h>
#include <stdlib.h>
#include <time.h>
#include <inttypes.h>
struct window {xcb_connection_t *connection; xcb_window_t id;};
static VkResult create_xcb(VkInstance instance, PFN_vkGetInstanceProcAddr get, void *platform, VkSurfaceKHR *surface) {
    struct window *window = platform;
    PFN_vkCreateXcbSurfaceKHR create = (PFN_vkCreateXcbSurfaceKHR)get(instance, "vkCreateXcbSurfaceKHR");
    if (!create) return VK_ERROR_EXTENSION_NOT_PRESENT;
    const VkXcbSurfaceCreateInfoKHR info = {.sType = VK_STRUCTURE_TYPE_XCB_SURFACE_CREATE_INFO_KHR,
        .connection = window->connection, .window = window->id};
    return create(instance, &info, NULL, surface);
}
static void require(int yes, const char *message) {
    if (!yes) {fprintf(stderr, "FAIL %s\n", message); exit(EXIT_FAILURE);}
}
static void pause_poll(void) {const struct timespec delay = {0, 1000000}; nanosleep(&delay, NULL);}
static void checked(xcb_connection_t *c, xcb_void_cookie_t cookie) {
    xcb_generic_error_t *error = xcb_request_check(c, cookie);
    require(!error, "XCB request"); free(error);
}
static void run(xcb_connection_t *c, xcb_screen_t *screen, uint16_t width, uint16_t height, int cancel) {
    struct window window = {c, xcb_generate_id(c)};
    checked(c, xcb_create_window_checked(c, XCB_COPY_FROM_PARENT, window.id,
        screen->root, 0, 0, width, height, 0, XCB_WINDOW_CLASS_INPUT_OUTPUT, screen->root_visual, 0, NULL));
    checked(c, xcb_map_window_checked(c, window.id));
    struct evnc_vk_live_wsi *owner = NULL, *second = NULL;
    int32_t vk_result = 0;
    enum evnc_vk_status status = evnc_vk_live_open(width, height, VK_KHR_XCB_SURFACE_EXTENSION_NAME,
        create_xcb, &window, NULL, &owner, &vk_result);
    printf("live open status=%d vk_result=%d\n", status, vk_result);
    require(status == EVNC_VK_OK && owner && !evnc_vk_live_unoccupied(), "persistent owner");
    require(evnc_vk_live_open(width, height, VK_KHR_XCB_SURFACE_EXTENSION_NAME,
        create_xcb, &window, NULL, &second, &vk_result) == EVNC_VK_BUDGET_REJECTED && !second,
        "single active/retiring owner");
    require(!evnc_vk_live_unoccupied(), "rejected competing open cannot clear occupancy");
    require(evnc_vk_live_close(&owner) == EVNC_LIVE_INVALID && owner, "cannot close active owner");
    uint32_t frames = 0;
    for (uint32_t tries = 0; frames < 32 && tries < 10000; ++tries) {
        enum evnc_vk_live_result result = evnc_vk_live_frame(owner, frames % 2 ? 0xcc8040ffu : 0x2040c0ffu);
        require(result == EVNC_LIVE_OK || result == EVNC_LIVE_BUSY, "frame submit");
        if (result == EVNC_LIVE_OK) ++frames;
        struct evnc_vk_live_stats stats;
        evnc_vk_live_stats(owner, &stats);
        require(stats.in_flight <= 1 && stats.pending <= stats.image_count, "bounded real GPU work");
        if (result == EVNC_LIVE_BUSY) pause_poll();
    }
    require(frames == 32, "32 real presents");
    if (cancel) {
        enum evnc_vk_live_result result = EVNC_LIVE_BUSY;
        for (int tries = 0; result == EVNC_LIVE_BUSY && tries < 10000; ++tries) {
            result = evnc_vk_live_test_acquire(owner);
            if (result == EVNC_LIVE_BUSY) pause_poll();
        }
        require(result == EVNC_LIVE_OK, "real acquire before cancellation");
    }
    evnc_vk_live_retire(owner);
    enum evnc_vk_live_result result = EVNC_LIVE_BUSY;
    for (int tries = 0; result == EVNC_LIVE_BUSY && tries < 10000; ++tries) {
        result = evnc_vk_live_poll(owner);
        if (result == EVNC_LIVE_BUSY) pause_poll();
    }
    require(result == EVNC_LIVE_RETIRED, "all work retired without waitIdle");
    struct evnc_vk_live_stats stats;
    evnc_vk_live_stats(owner, &stats);
    printf("live %ux%u acquired=%" PRIu64 " submitted=%" PRIu64 " presented=%" PRIu64
           " retired=%" PRIu64 " released=%" PRIu64 " pending=%u\n", width, height,
           stats.acquired, stats.submitted, stats.presents, stats.retired, stats.released, stats.pending);
    require(stats.acquired == 32u + (uint32_t)cancel && stats.submitted == 32 && stats.presents == 32
        && stats.retired == 32 && stats.released == (uint32_t)cancel && !stats.held_image
        && !stats.in_flight && !stats.pending && !stats.blocked, "actual retirement evidence");
    require(evnc_vk_live_frame(owner, 0) == EVNC_LIVE_RETIRED, "no new acquire after retirement");
    require(evnc_vk_live_close(&owner) == EVNC_LIVE_OK && !owner && evnc_vk_live_unoccupied(), "safe close");
    checked(c, xcb_destroy_window_checked(c, window.id));
}
int main(void) {
    int index = 0;
    xcb_connection_t *c = xcb_connect(NULL, &index);
    require(c && !xcb_connection_has_error(c), "XCB connection");
    xcb_screen_iterator_t it = xcb_setup_roots_iterator(xcb_get_setup(c));
    for (int i = 0; i < index && it.rem; ++i) xcb_screen_next(&it);
    require(it.rem && it.data, "XCB screen");
    run(c, it.data, 637, 371, 0);
    run(c, it.data, 1280, 720, 1);
    run(c, it.data, 637, 371, 1);
    xcb_disconnect(c);
    puts("PASS persistent WSI owner, bounded polling, actual pre-submit release, safe close/reopen");
    return 0;
}
