/* SPDX-License-Identifier: MIT */
#define _POSIX_C_SOURCE 200809L
#define VK_USE_PLATFORM_XCB_KHR
#include <xcb/xcb.h>
#include "live_wsi.h"
#include "unified_arena.h"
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
/* One device + allocation, multiple independent Surface owners. No texture
 * budget callback and no staging buffer. Readback tested by unified_oracle. */
static void direct(xcb_connection_t *c, xcb_screen_t *screen) {
    struct evnc_uvpp_map map={0};
    require(evnc_uvpp_open(637,371,8u*1024*1024,VK_KHR_XCB_SURFACE_EXTENSION_NAME,&map)==EVNC_VK_OK,
        "detached arena on graphics family");
    struct evnc_uvpp_arena *arena=map.owner;
    VkDevice device=arena->device.surface.device;
    for (uint32_t generation=0; generation<3; ++generation) {
        uint16_t width=generation==1 ? 320 : 637, height=generation==1 ? 186 : 371;
        struct window window={c,xcb_generate_id(c)};
        checked(c,xcb_create_window_checked(c,XCB_COPY_FROM_PARENT,window.id,screen->root,
            0,0,width,height,0,XCB_WINDOW_CLASS_INPUT_OUTPUT,screen->root_visual,0,NULL));
        checked(c,xcb_map_window_checked(c,window.id));
        struct evnc_vk_live_wsi *o=NULL;
        int32_t vk=0;
        require(evnc_vk_live_open_direct(637,371,width,height,create_xcb,&window,NULL,arena,&o,&vk)==EVNC_VK_OK,
            "attach direct Surface");
        for (uint32_t version=1; version<=6; ++version) {
            uint32_t table=version%3;
            for (uint32_t tile=0; tile<arena->tiles; ++tile)
                map.tables[UVPP_HEADER+table*arena->tiles+tile]=table*arena->tiles+tile;
            require(evnc_uvpp_publish(arena,table,0,0,637,371)==VK_SUCCESS,"direct table");
            enum evnc_vk_live_result result=EVNC_LIVE_BUSY;
            for (int i=0;i<10000 && result==EVNC_LIVE_BUSY;++i) {
                result=evnc_vk_live_direct_draw(o,version);
                if (result==EVNC_LIVE_BUSY) pause_poll();
            }
            require(result==EVNC_LIVE_OK && evnc_vk_live_submission_pending(o),"direct bounded flight");
            result=EVNC_LIVE_BUSY;
            for (int i=0;i<10000 && result==EVNC_LIVE_BUSY;++i) {
                result=evnc_vk_live_poll_direct_completion(o);
                require(result==EVNC_LIVE_BUSY || result==EVNC_LIVE_OK,"direct fence query");
                if (result==EVNC_LIVE_BUSY) pause_poll();
            }
            require(result==EVNC_LIVE_OK && !evnc_vk_live_submission_pending(o),"direct graphics and owner proof");
            struct evnc_vk_texture_stats stats;
            evnc_vk_live_texture_stats(o,&stats);
            require(stats.committed_version==version && stats.submitted_version==version &&
                    !stats.staging_bytes && !stats.image_bytes && !stats.uploaded_bytes,"zero copy + exact version");
        }
        evnc_vk_live_retire(o);
        enum evnc_vk_live_result result=EVNC_LIVE_BUSY;
        for (int i=0;i<10000 && result==EVNC_LIVE_BUSY;++i) {
            result=evnc_vk_live_close(&o);
            if (result==EVNC_LIVE_BUSY) pause_poll();
        }
        require(result==EVNC_LIVE_OK && !o && map.valid(arena) && device==arena->device.surface.device,
            "Surface retirement preserves device and arena");
        checked(c,xcb_destroy_window_checked(c,window.id));
    }
    map.release(arena);
    puts("PASS direct WSI: three Surface generations, one arena, 18 draws, zero staging and texture bytes");
}
int main(void) {
    require(evnc_vk_live_test_retirement() == 0, "fault-injected fence and WSI retirement");
    int index = 0;
    xcb_connection_t *c = xcb_connect(NULL, &index);
    require(c && !xcb_connection_has_error(c), "XCB connection");
    xcb_screen_iterator_t it = xcb_setup_roots_iterator(xcb_get_setup(c));
    for (int i = 0; i < index && it.rem; ++i) xcb_screen_next(&it);
    require(it.rem && it.data, "XCB screen");
    run(c, it.data, 637, 371, 0);
    run(c, it.data, 1280, 720, 1);
    run(c, it.data, 637, 371, 1);
    direct(c, it.data);
    xcb_disconnect(c);
    puts("PASS persistent WSI owner, bounded polling, actual pre-submit release, safe close/reopen");
    return 0;
}
