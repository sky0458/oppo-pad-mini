/* SPDX-License-Identifier: MIT */
#define _POSIX_C_SOURCE 200809L
#define VK_USE_PLATFORM_XCB_KHR
#include <xcb/xcb.h>
#include "live_wsi.h"
#include "pattern.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <inttypes.h>
#define MIB (1024u * 1024u)
extern void *evnc_test_budget_new(uint32_t);
extern int32_t evnc_test_budget_reserve(void *, uint64_t, uint64_t);
extern void evnc_test_budget_release(void *);
extern uint64_t evnc_test_budget_usage(void *);
extern int32_t evnc_test_budget_finish(void *, uint32_t);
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
static void ready(struct evnc_vk_live_wsi *o) {
    for (int i = 0; i < 10000; ++i) {
        enum evnc_vk_live_result r = evnc_vk_live_poll(o);
        if (r == EVNC_LIVE_OK) return;
        require(r == EVNC_LIVE_BUSY, "owner poll");
        pause_poll();
    }
    require(0, "owner polling timeout");
}
static void upload(struct evnc_vk_live_wsi *o, uint8_t *scratch, uint64_t capacity,
        struct region a, uint32_t format, bool updated) {
    size_t stride = (size_t)a.w * 4 + 8; /* exercise padded input rows */
    size_t length = stride * (a.h - 1) + (size_t)a.w * 4;
    require(length <= capacity, "scratch bounds");
    for (uint32_t y = 0; y < a.h; ++y) for (uint32_t x = 0; x < a.w; ++x)
        pixel(a.x+x, a.y+y, updated, format, scratch + y*stride + x*4);
    struct evnc_vk_upload u = {.x = a.x, .y = a.y, .width = a.w, .height = a.h,
        .stride = stride, .length = length, .pixels = scratch};
    ready(o);
    require(evnc_vk_live_upload(o, &u) == EVNC_LIVE_OK, "async upload");
    /* The owner copies synchronously, so input is immediately reusable.
     * Never overwrite GPU staging until fence proof. */
    memset(scratch, 0xa5, length);
    ready(o);
}
static void seed(struct evnc_vk_live_wsi *o, uint8_t *scratch, uint64_t capacity,
        uint32_t w, uint32_t h, uint32_t format, uint64_t version) {
    require(evnc_vk_live_begin(o, 0, version, 1) == EVNC_LIVE_OK, "seed begin");
    require(evnc_vk_live_frame(o, 0) == EVNC_LIVE_INVALID, "no partial seed draw");
    uint32_t rows = (uint32_t)(capacity / ((uint64_t)w * 4 + 8));
    require(rows > 0, "at least one padded row");
    for (uint32_t y = 0; y < h;) {
        uint32_t n = rows < h-y ? rows : h-y;
        upload(o, scratch, capacity, (struct region){0,y,w,n}, format, false);
        y += n;
        if (y < h) require(evnc_vk_live_commit(o) == EVNC_LIVE_INVALID, "incomplete seed rejection");
    }
    require(evnc_vk_live_commit(o) == EVNC_LIVE_OK, "complete seed commit");
}
static uint64_t verify(struct evnc_vk_live_wsi *o, uint32_t w, uint32_t h, struct region changed, bool updated) {
    uint32_t next = 0;
    while (next < h) {
        enum evnc_vk_live_result r = EVNC_LIVE_BUSY;
        for (int i = 0; r == EVNC_LIVE_BUSY && i < 10000; ++i) {
            r = evnc_vk_live_frame(o, 0);
            if (r == EVNC_LIVE_BUSY) pause_poll();
        }
        require(r == EVNC_LIVE_OK, "sampled submit");
        const uint8_t *pixels = NULL;
        uint32_t y=0, rows=0, format=0;
        r = EVNC_LIVE_BUSY;
        for (int i = 0; r == EVNC_LIVE_BUSY && i < 10000; ++i) {
            r = evnc_vk_live_test_readback(o, &pixels, &y, &rows, &format);
            if (r == EVNC_LIVE_BUSY) pause_poll();
        }
        require(r == EVNC_LIVE_OK && pixels && y == next && rows && rows <= h-y, "bounded output readback");
        for (uint32_t dy=0; dy<rows; ++dy) for (uint32_t x=0; x<w; ++x) {
            uint8_t expected[4];
            pixel(x, y+dy, updated && contains(changed,x,y+dy), format, expected);
            require(memcmp(pixels+((size_t)dy*w+x)*4, expected, 4)==0, "sampled output pixel");
        }
        next += rows;
    }
    return (uint64_t)w*h;
}
static void run(xcb_connection_t *c, xcb_screen_t *screen, uint16_t w, uint16_t h, uint64_t capacity) {
    struct window window={c,xcb_generate_id(c)};
    checked(c,xcb_create_window_checked(c,XCB_COPY_FROM_PARENT,window.id,screen->root,0,0,w,h,0,
        XCB_WINDOW_CLASS_INPUT_OUTPUT,screen->root_visual,0,NULL));
    checked(c,xcb_map_window_checked(c,window.id));
    struct evnc_vk_live_wsi *owner=NULL;
    int32_t vk=0;
    void *budget=evnc_test_budget_new(0);
    struct evnc_vk_memory_owner admission={budget,evnc_test_budget_reserve,evnc_test_budget_release};
    require(evnc_vk_live_open_texture(w,h,capacity,VK_KHR_XCB_SURFACE_EXTENSION_NAME,create_xcb,&window,NULL,
        &admission,&owner,&vk)==EVNC_VK_BUDGET_REJECTED && !owner, "CPU budget rejection");
    require(evnc_test_budget_finish(budget,0)==0, "rejection without leaked tickets");
    budget=evnc_test_budget_new(1); admission.context=budget;
    enum evnc_vk_status status=evnc_vk_live_open_texture(w,h,capacity,VK_KHR_XCB_SURFACE_EXTENSION_NAME,
        create_xcb,&window,NULL,&admission,&owner,&vk);
    printf("textured open %ux%u status=%d vk=%d\n",w,h,status,vk);
    require(status==EVNC_VK_OK && owner,"textured open");
    struct evnc_vk_texture_stats stats;
    evnc_vk_live_texture_stats(owner,&stats);
    uint64_t reservation=stats.image_bytes+stats.staging_bytes;
    uint32_t format=stats.format;
    require(reservation && evnc_test_budget_usage(budget)==reservation,"real allocated bytes retained");
    require(evnc_vk_live_frame(owner,0)==EVNC_LIVE_INVALID,"no draw before seed");
    uint8_t *scratch=malloc((size_t)capacity);
    require(scratch!=NULL,"bounded fixture chunk");
    struct region changed={w/3,h/3,19,17};
    uint64_t pixels=0;
    seed(owner,scratch,capacity,w,h,format,1);
    pixels+=verify(owner,w,h,changed,false);
    require(evnc_vk_live_begin(owner,99,2,0)==EVNC_LIVE_INVALID,"stale base");
    require(evnc_vk_live_begin(owner,1,3,0)==EVNC_LIVE_OK,"skip-version delta");
    upload(owner,scratch,capacity,changed,format,true);
    require(evnc_vk_live_frame(owner,0)==EVNC_LIVE_INVALID,"no partial delta draw");
    require(evnc_vk_live_commit(owner)==EVNC_LIVE_OK,"delta commit");
    pixels+=verify(owner,w,h,changed,true);
    evnc_vk_live_texture_stats(owner,&stats);
    require(stats.committed_version==3 && stats.submitted_version==3
        && stats.uploaded_bytes==(uint64_t)w*h*4+(uint64_t)changed.w*changed.h*4,"exact logical upload bytes");
    require(evnc_vk_live_begin(owner,3,4,0)==EVNC_LIVE_OK,"aborted delta begin");
    upload(owner,scratch,capacity,changed,format,false);
    require(evnc_vk_live_abort(owner)==EVNC_LIVE_OK,"abort invalidates texture");
    require(evnc_vk_live_frame(owner,0)==EVNC_LIVE_INVALID,"no stale draw");
    require(evnc_vk_live_begin(owner,3,5,0)==EVNC_LIVE_INVALID,"invalid base requires seed");
    seed(owner,scratch,capacity,w,h,format,5);
    pixels+=verify(owner,w,h,changed,false);
    evnc_vk_live_texture_stats(owner,&stats);
    require(stats.committed_version==5 && stats.submitted_version==5 && stats.valid,"reseed");
    require(evnc_test_budget_usage(budget)==reservation,"tickets survive frames");
    free(scratch);
    evnc_vk_live_retire(owner);
    enum evnc_vk_live_result result=EVNC_LIVE_BUSY;
    for (int i=0; result==EVNC_LIVE_BUSY && i<10000; ++i) {
        result=evnc_vk_live_close(&owner);
        if (result==EVNC_LIVE_BUSY) pause_poll();
    }
    require(result==EVNC_LIVE_OK && !owner,"safe close");
    require(evnc_test_budget_usage(budget)==0 && evnc_test_budget_finish(budget,1)==0,"release only after GPU destruction");
    printf("PASS live texture %ux%u verified_pixels=%" PRIu64 " admitted_bytes=%" PRIu64 " uploaded_bytes=%" PRIu64 "\n",
        w,h,pixels,reservation,stats.uploaded_bytes);
    checked(c,xcb_destroy_window_checked(c,window.id));
}
int main(void) {
    int index=0; xcb_connection_t *c=xcb_connect(NULL,&index);
    require(c && !xcb_connection_has_error(c),"XCB connection");
    xcb_screen_iterator_t it=xcb_setup_roots_iterator(xcb_get_setup(c));
    for(int i=0;i<index && it.rem;++i)xcb_screen_next(&it);
    require(it.rem && it.data,"screen");
    run(c,it.data,637,371,64*1024);
    run(c,it.data,3840,2160,8*MIB);
    xcb_disconnect(c);
    return 0;
}
