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
extern void *evnc_test_compute_budget_new(uint32_t,uint32_t);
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
        require(evnc_vk_live_test_texture_layout(o)==VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            "seed chunks retain transfer layout");
        y += n;
        if (y < h) require(evnc_vk_live_commit(o) == EVNC_LIVE_INVALID, "incomplete seed rejection");
    }
    require(evnc_vk_live_commit(o) == EVNC_LIVE_OK, "complete seed commit");
    require(evnc_vk_live_test_texture_layout(o)==VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        "commit does not submit a redundant shader transition");
}
static uint64_t verify_regions(struct evnc_vk_live_wsi *o, uint32_t w, uint32_t h,
        const struct region *changes, size_t count, bool updated, bool already_submitted, bool compute) {
    uint32_t next = 0;
    while (next < h) {
        enum evnc_vk_live_result r = already_submitted ? EVNC_LIVE_OK : EVNC_LIVE_BUSY;
        already_submitted = false;
        for (int i = 0; r == EVNC_LIVE_BUSY && i < 10000; ++i) {
            r = evnc_vk_live_frame(o, 0);
            if (r == EVNC_LIVE_BUSY) pause_poll();
        }
        require(r == EVNC_LIVE_OK, "sampled submit");
        require(evnc_vk_live_test_texture_layout(o)==(compute ? VK_IMAGE_LAYOUT_GENERAL
            : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL),
            "accepted draw owns shader layout");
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
            bool changed = false;
            if (updated) for (size_t i=0;i<count;++i) changed |= contains(changes[i],x,y+dy);
            pixel(x, y+dy, changed, format, expected);
            require(memcmp(pixels+((size_t)dy*w+x)*4, expected, 4)==0, "sampled output pixel");
        }
        next += rows;
    }
    return (uint64_t)w*h;
}
static uint64_t verify_from(struct evnc_vk_live_wsi *o, uint32_t w, uint32_t h, struct region changed,
        bool updated, bool already_submitted) {
    return verify_regions(o,w,h,&changed,1,updated,already_submitted,false);
}
static uint64_t verify(struct evnc_vk_live_wsi *o, uint32_t w, uint32_t h, struct region changed, bool updated) {
    return verify_from(o,w,h,changed,updated,false);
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
    require(evnc_vk_live_unoccupied(), "failed open released WSI occupancy");
    require(evnc_test_budget_finish(budget,0)==0, "rejection without leaked tickets");
    budget=evnc_test_budget_new(1); admission.context=budget;
    enum evnc_vk_status status=evnc_vk_live_open_texture(w,h,capacity,VK_KHR_XCB_SURFACE_EXTENSION_NAME,
        create_xcb,&window,NULL,&admission,&owner,&vk);
    printf("textured open %ux%u status=%d vk=%d\n",w,h,status,vk);
    require(status==EVNC_VK_OK && owner && !evnc_vk_live_unoccupied(),"textured open");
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
    require(result==EVNC_LIVE_OK && !owner && evnc_vk_live_unoccupied(),"safe close");
    require(evnc_test_budget_usage(budget)==0 && evnc_test_budget_finish(budget,1)==0,"release only after GPU destruction");
    printf("PASS live texture %ux%u verified_pixels=%" PRIu64 " admitted_bytes=%" PRIu64 " uploaded_bytes=%" PRIu64 "\n",
        w,h,pixels,reservation,stats.uploaded_bytes);
    checked(c,xcb_destroy_window_checked(c,window.id));
}
/* SPDX-License-Identifier: MIT
 * Real Rust frame registry / RFB RAW -> immutable lease -> mapped staging.
 * Linked only in the isolated software WSI oracle. */
#include "../jni/gpu_lease_bridge.h"
#include "sparse_lease.h"
extern int64_t evnc_frame_required(uint32_t,uint32_t,uint32_t,uint32_t,uint32_t);
extern int64_t evnc_frame_create(uint64_t,uint64_t,uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,size_t,size_t,int32_t);
extern int64_t evnc_frame_begin(uint64_t);
extern int64_t evnc_frame_raw(uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,const uint8_t*,size_t);
extern int64_t evnc_frame_commit_auto(uint64_t);
extern int64_t evnc_frame_acquire(uint64_t,uint64_t);
extern int64_t evnc_frame_finish(uint64_t,int32_t);
extern int64_t evnc_frame_surface_plan(uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,int32_t*);
extern int64_t evnc_frame_close(uint64_t);
struct lease_chunk {uint64_t capture; uint32_t x,y,w,h;};
static int64_t fill_lease(void *context,uint64_t version,uint32_t format,void *destination,size_t length) {
    const struct lease_chunk *c=context;
    if(format!=VK_FORMAT_B8G8R8A8_UNORM && format!=VK_FORMAT_R8G8B8A8_UNORM)return -1;
    return evnc_gpu_lease_copy_v1(c->capture,version,c->x,c->y,c->w,c->h,destination,length,
        format==VK_FORMAT_B8G8R8A8_UNORM?0u:1u);
}
static void raw_region(uint64_t session,struct region a,uint32_t offset_x,uint32_t offset_y,bool updated) {
    /* A single bounded RFB packet fixture, not a second framebuffer. */
    uint8_t *raw=malloc(256*1024);
    require(raw!=NULL && a.w && a.w<=65536,"bounded raw fixture");
    uint32_t rows=65536/a.w;
    for(uint32_t y=0;y<a.h;) {
        uint32_t n=rows<a.h-y?rows:a.h-y;
        for(uint32_t dy=0;dy<n;++dy)for(uint32_t x=0;x<a.w;++x)
            pixel(a.x+x-offset_x,a.y+y+dy-offset_y,updated,VK_FORMAT_B8G8R8A8_UNORM,
                raw+((size_t)dy*a.w+x)*4);
        require(evnc_frame_raw(session,a.x,a.y+y,a.w,n,4,raw,(size_t)a.w*n*4)==0,"real RFB RAW");
        y+=n;
    }
    free(raw);
}
/* Independently verify both byte orders, exact region clipping and bounds
 * before using the same ABI as a GPU staging writer. */
static void verify_lease_copy(uint64_t capture,uint32_t ox,uint32_t oy) {
    uint32_t guarded[2+7*5];
    uint8_t *bytes=(uint8_t *)(guarded+1);
    for(uint32_t fmt=0;fmt<=1;++fmt){
        for(size_t i=0;i<sizeof(guarded)/sizeof(guarded[0]);++i)guarded[i]=0xdeadbeefu;
        require(evnc_gpu_lease_copy_v1(capture,1,ox+29,oy+30,7,5,guarded+1,7*5*4,fmt)==7*5*4,
            "cross-tile region with both channel orders");
        for(uint32_t y=0;y<5;++y)for(uint32_t x=0;x<7;++x){
            uint8_t expected[4];
            pixel(29+x,30+y,false,fmt==0?VK_FORMAT_B8G8R8A8_UNORM:VK_FORMAT_R8G8B8A8_UNORM,expected);
            require(memcmp(bytes+((size_t)y*7+x)*4,expected,4)==0,"region exact channels");
        }
        require(guarded[0]==0xdeadbeefu && guarded[36]==0xdeadbeefu,"guard bytes intact");
        require(evnc_gpu_lease_copy_v1(capture,2,ox+29,oy+30,7,5,guarded+1,7*5*4,fmt)<0,"wrong sequence");
        require(evnc_gpu_lease_copy_v1(capture,1,ox+29,oy+30,7,5,guarded+1,7*5*4-1,fmt)<0,"short mapping");
        require(evnc_gpu_lease_copy_v1(capture,1,ox+29,oy+30,7,5,guarded+1,7*5*4,2)<0,"unknown format");
    }
}
static void lease_upload(struct evnc_vk_live_wsi *o,uint64_t capture,struct region area,uint32_t ox,uint32_t oy) {
    ready(o);
    struct lease_chunk chunk={capture,area.x+ox,area.y+oy,area.w,area.h};
    require(evnc_vk_live_upload_fill(o,area.x,area.y,area.w,area.h,fill_lease,&chunk)==EVNC_LIVE_OK,
        "real immutable lease directly into GPU mapping");
    ready(o);
}
static void run_lease(xcb_connection_t *c,xcb_screen_t *screen,uint16_t w,uint16_t h,uint64_t capacity,uint32_t ox,uint32_t oy) {
    struct window window={c,xcb_generate_id(c)};
    checked(c,xcb_create_window_checked(c,XCB_COPY_FROM_PARENT,window.id,screen->root,0,0,w,h,0,
        XCB_WINDOW_CLASS_INPUT_OUTPUT,screen->root_visual,0,NULL));
    checked(c,xcb_map_window_checked(c,window.id));
    uint32_t sw=w+ox,sh=h+oy;
    int64_t required=evnc_frame_required(sw,sh,32,32,0);
    require(required>0 && required<=160ll*MIB,"actual CPU reservation");
    int64_t session=evnc_frame_create(41,1,1,sw,sh,32,32,0,(size_t)required,64*MIB,1);
    require(session>0,"real Native Pixel Store");
    require(evnc_frame_begin(session)==0,"begin source seed");
    raw_region(session,(struct region){0,0,sw,sh},ox,oy,false);
    require(evnc_frame_commit_auto(session)==1,"source seed commit");
    int64_t capture=evnc_frame_acquire(session,71);
    require(capture>0,"source seed lease");
    verify_lease_copy((uint64_t)capture,ox,oy);
    struct evnc_vk_live_wsi *owner=NULL;
    int32_t vk=0;
    void *budget=evnc_test_budget_new(1);
    struct evnc_vk_memory_owner admission={budget,evnc_test_budget_reserve,evnc_test_budget_release};
    enum evnc_vk_status status=evnc_vk_live_open_texture(w,h,capacity,VK_KHR_XCB_SURFACE_EXTENSION_NAME,create_xcb,&window,NULL,&admission,&owner,&vk);
    require(status==EVNC_VK_OK && owner,"real lease textured owner");
    struct region changed={w/3,h/3,19,17};
    require(evnc_vk_live_begin(owner,0,1,1)==EVNC_LIVE_OK,"seed transaction");
    struct lease_chunk bad={(uint64_t)capture+1,ox,oy,w,1};
    require(evnc_vk_live_upload_fill(owner,0,0,w,1,fill_lease,&bad)==EVNC_LIVE_INVALID,"stale capture rejected");
    uint32_t rows=(uint32_t)(capacity/((uint64_t)w*4));
    for(uint32_t y=0;y<h;) {
        uint32_t n=rows<h-y?rows:h-y;
        lease_upload(owner,capture,(struct region){0,y,w,n},ox,oy);
        y+=n;
    }
    /* All source bytes have been copied; GPU reads staging, not the store.
     * This bridge deliberately does not acknowledge the source applied token. */
    require(evnc_frame_finish(capture,0)==0,"release source after copy");
    require(evnc_vk_live_commit(owner)==EVNC_LIVE_OK,"seed GPU commit");
    uint64_t pixels=verify(owner,w,h,changed,false);
    require(evnc_frame_begin(session)==0,"source delta 1");
    raw_region(session,(struct region){changed.x+ox,changed.y+oy,changed.w,8},ox,oy,true);
    require(evnc_frame_commit_auto(session)==2,"source version 2");
    require(evnc_frame_begin(session)==0,"source delta 2");
    raw_region(session,(struct region){changed.x+ox,changed.y+oy+8,changed.w,9},ox,oy,true);
    require(evnc_frame_commit_auto(session)==3,"source version 3");
    capture=evnc_frame_acquire(session,71);
    require(capture>0,"latest source lease");
    require(evnc_vk_live_begin(owner,1,3,0)==EVNC_LIVE_OK,"skip version delta");
    bad=(struct lease_chunk){(uint64_t)capture,sw,0,changed.w,changed.h};
    require(evnc_vk_live_upload_fill(owner,changed.x,changed.y,changed.w,changed.h,fill_lease,&bad)==EVNC_LIVE_INVALID,"out of bounds source");
    lease_upload(owner,capture,changed,ox,oy);
    require(evnc_frame_finish(capture,0)==0,"release latest lease");
    require(evnc_frame_close(session)==0,"close CPU owner before GPU present");
    require(evnc_vk_live_commit(owner)==EVNC_LIVE_OK,"delta GPU commit");
    pixels+=verify(owner,w,h,changed,true);
    struct evnc_vk_texture_stats stats;
    evnc_vk_live_texture_stats(owner,&stats);
    require(stats.committed_version==3 && stats.submitted_version==3
        && stats.uploaded_bytes==(uint64_t)w*h*4+(uint64_t)changed.w*changed.h*4,"exact direct upload bytes");
    evnc_vk_live_retire(owner);
    enum evnc_vk_live_result result=EVNC_LIVE_BUSY;
    for(int i=0;result==EVNC_LIVE_BUSY && i<10000;++i){
        result=evnc_vk_live_close(&owner);
        if(result==EVNC_LIVE_BUSY)pause_poll();
    }
    require(result==EVNC_LIVE_OK && !owner,"lease GPU close");
    require(evnc_test_budget_finish(budget,1)==0,"GPU tickets returned");
    printf("PASS real CPU lease -> mapped staging -> Vulkan WSI %ux%u crop=%u,%u pixels=%" PRIu64
        " bytes=%" PRIu64 " cpu_reserved=%" PRId64 "\n",w,h,ox,oy,pixels,stats.uploaded_bytes,required);
    checked(c,xcb_destroy_window_checked(c,window.id));
}

static void lease_finish(struct evnc_vk_live_wsi *o,uint64_t capture,struct region area,uint32_t ox,uint32_t oy) {
    struct lease_chunk chunk={capture,area.x+ox,area.y+oy,area.w,area.h};
    enum evnc_vk_live_result result=EVNC_LIVE_BUSY;
    for(int i=0;result==EVNC_LIVE_BUSY && i<10000;++i){
        result=evnc_vk_live_finish_fill(o,area.x,area.y,area.w,area.h,fill_lease,&chunk);
        if(result==EVNC_LIVE_BUSY)pause_poll();
    }
    require(result==EVNC_LIVE_OK,"single final upload+draw submit");
    struct evnc_vk_upload_timing timing;
    evnc_vk_live_upload_timing(o,&timing);
    require(timing.valid && timing.fused==1 && timing.chunks==timing.fences+1,
        "exact standalone fences plus final combined submission");
    printf("PASS fused upload+draw chunks=%" PRIu64 " standaloneFences=%" PRIu64 "\n",timing.chunks,timing.fences);
}
static void run_planned(xcb_connection_t *c,xcb_screen_t *screen,uint16_t w,uint16_t h,uint64_t capacity,uint32_t ox,uint32_t oy) {
    struct window window={c,xcb_generate_id(c)};
    checked(c,xcb_create_window_checked(c,XCB_COPY_FROM_PARENT,window.id,screen->root,0,0,w,h,0,
        XCB_WINDOW_CLASS_INPUT_OUTPUT,screen->root_visual,0,NULL));
    checked(c,xcb_map_window_checked(c,window.id));
    uint32_t sw=w+ox,sh=h+oy;
    int64_t required=evnc_frame_required(sw,sh,32,32,0);
    require(required>0 && required<=160ll*MIB,"actual CPU reservation");
    int64_t session=evnc_frame_create(41,1,1,sw,sh,32,32,0,(size_t)required,64*MIB,1);
    require(session>0,"real Native Pixel Store");
    require(evnc_frame_begin(session)==0,"begin source seed");
    raw_region(session,(struct region){0,0,sw,sh},ox,oy,false);
    require(evnc_frame_commit_auto(session)==1,"source seed commit");
    int64_t capture=evnc_frame_acquire(session,71);
    require(capture>0,"source seed lease");
    verify_lease_copy((uint64_t)capture,ox,oy);
    int64_t plan[6];
    const uint64_t epoch=19;
    require(evnc_gpu_lease_plan_v1(capture,epoch,0,ox,oy,w,h,plan)==2
        && plan[0]==0 && plan[1]==1 && plan[2]==0 && plan[3]==0 && plan[4]==w && plan[5]==h,"real full seed plan");
    require(evnc_gpu_lease_ack_v1(capture,epoch,1,1)<0,"incomplete seed rejected");
    uint32_t guard=0xdeadbeefu;
    require(evnc_gpu_lease_copy_v1(capture,1,ox,oy+1,1,1,&guard,4,0)<0
        && guard==0xdeadbeefu,"wrong row-band cannot alter staging");
    int32_t cpu_damage[4];
    require(evnc_frame_surface_plan(capture,ox,oy,w,h,cpu_damage)<0,"cannot mix CPU and GPU apply");
    struct evnc_vk_live_wsi *owner=NULL;
    int32_t vk=0;
    void *budget=evnc_test_budget_new(1);
    struct evnc_vk_memory_owner admission={budget,evnc_test_budget_reserve,evnc_test_budget_release};
    enum evnc_vk_status status=evnc_vk_live_open_texture(w,h,capacity,VK_KHR_XCB_SURFACE_EXTENSION_NAME,create_xcb,&window,NULL,&admission,&owner,&vk);
    require(status==EVNC_VK_OK && owner,"real lease textured owner");
    struct region changed={w/3,h/3,19,17};
    require(evnc_vk_live_begin(owner,0,1,1)==EVNC_LIVE_OK,"seed transaction");
    struct lease_chunk bad={(uint64_t)capture+1,ox,oy,w,1};
    require(evnc_vk_live_upload_fill(owner,0,0,w,1,fill_lease,&bad)==EVNC_LIVE_INVALID,"stale capture rejected");
    uint32_t rows=(uint32_t)(capacity/((uint64_t)w*4));
    require(evnc_vk_live_finish_fill(owner,0,0,w,1,fill_lease,&bad)==EVNC_LIVE_INVALID,
        "incomplete fused seed rejected before callback");
    for(uint32_t y=0;y<h;) {
        uint32_t n=rows<h-y?rows:h-y;
        struct region band={0,y,w,n};
        if(y+n==h) lease_finish(owner,capture,band,ox,oy);
        else lease_upload(owner,capture,band,ox,oy);
        y+=n;
    }
    struct evnc_vk_texture_stats seed_stats;
    evnc_vk_live_texture_stats(owner,&seed_stats);
    require(evnc_gpu_lease_ack_v1(capture,epoch,seed_stats.committed_version,seed_stats.submitted_version)==0,"seed ack");
    require(evnc_frame_finish(capture,1)==0,"seed acknowledged");
    uint64_t pixels=verify_from(owner,w,h,changed,false,true);
    require(evnc_frame_begin(session)==0,"source delta 1");
    raw_region(session,(struct region){changed.x+ox,changed.y+oy,changed.w,8},ox,oy,true);
    require(evnc_frame_commit_auto(session)==2,"source version 2");
    require(evnc_frame_begin(session)==0,"source delta 2");
    raw_region(session,(struct region){changed.x+ox,changed.y+oy+8,changed.w,9},ox,oy,true);
    require(evnc_frame_commit_auto(session)==3,"source version 3");
    capture=evnc_frame_acquire(session,71);
    require(capture>0,"latest source lease");
    require(evnc_gpu_lease_plan_v1(capture,epoch,1,ox,oy,w,h,plan)==1
        && plan[0]==1 && plan[1]==3,"real skipped-version damage");
    struct region damage={(uint32_t)plan[2],(uint32_t)plan[3],
        (uint32_t)(plan[4]-plan[2]),(uint32_t)(plan[5]-plan[3])};
    require(damage.w && damage.h && damage.x+damage.w<=w && damage.y+damage.h<=h
        && contains(damage,changed.x,changed.y) && contains(damage,changed.x+changed.w-1,changed.y+changed.h-1)
        && (uint64_t)damage.w*damage.h<(uint64_t)w*h,"sparse damage contains all changes");
    require(evnc_vk_live_begin(owner,1,3,0)==EVNC_LIVE_OK,"skip version delta");
    bad=(struct lease_chunk){(uint64_t)capture,sw,0,changed.w,changed.h};
    require(evnc_vk_live_upload_fill(owner,changed.x,changed.y,changed.w,changed.h,fill_lease,&bad)==EVNC_LIVE_INVALID,"out of bounds source");
    uint32_t delta_rows=(uint32_t)(capacity/((uint64_t)damage.w*4));
    for(uint32_t y=0;y<damage.h;){
        uint32_t n=delta_rows<damage.h-y?delta_rows:damage.h-y;
        struct region band={damage.x,damage.y+y,damage.w,n};
        if(y+n==damage.h) lease_finish(owner,capture,band,ox,oy);
        else lease_upload(owner,capture,band,ox,oy);
        y+=n;
    }
    struct evnc_vk_texture_stats stats;
    evnc_vk_live_texture_stats(owner,&stats);
    require(stats.committed_version==3 && stats.submitted_version==3
        && stats.uploaded_bytes==(uint64_t)w*h*4+(uint64_t)damage.w*damage.h*4,"exact planned bytes");
    require(evnc_gpu_lease_ack_v1(capture,epoch+1,3,3)<0,"wrong owner rejected");
    require(evnc_gpu_lease_ack_v1(capture,epoch,stats.committed_version,stats.submitted_version)==0,"delta ack");
    require(evnc_frame_finish(capture,1)==0,"delta finish");
    pixels+=verify_from(owner,w,h,changed,true,true);
    capture=evnc_frame_acquire(session,71);
    require(capture>0&&evnc_gpu_lease_plan_v1(capture,epoch,3,ox,oy,w,h,plan)==0,"unchanged crop");
    require(evnc_gpu_lease_ack_v1(capture,epoch,3,3)==0&&evnc_frame_finish(capture,1)==0,"unchanged no upload");
    capture=evnc_frame_acquire(session,71);
    require(capture>0 && evnc_frame_surface_plan(capture,ox,oy,w,h,cpu_damage)==1
        && cpu_damage[0]==0 && cpu_damage[1]==0 && cpu_damage[2]==w && cpu_damage[3]==h,
        "GPU acknowledgement cannot certify CPU buffer");
    require(evnc_frame_finish(capture,0)==0,"discard CPU fallback plan");
    capture=evnc_frame_acquire(session,71);
    require(capture>0&&evnc_gpu_lease_plan_v1(capture,epoch+1,0,ox,oy,w,h,plan)==2,"new owner full seed");
    require(evnc_frame_finish(capture,1)<0,"unconfirmed finish rejected");
    capture=evnc_frame_acquire(session,71);
    require(capture>0&&evnc_gpu_lease_plan_v1(capture,epoch,3,ox,oy,w,h,plan)<0,"failed plan invalidates baseline");
    require(evnc_frame_finish(capture,0)==0&&evnc_frame_close(session)==0,"discard and close");
    evnc_vk_live_retire(owner);
    enum evnc_vk_live_result result=EVNC_LIVE_BUSY;
    for(int i=0;result==EVNC_LIVE_BUSY && i<10000;++i){
        result=evnc_vk_live_close(&owner);
        if(result==EVNC_LIVE_BUSY)pause_poll();
    }
    require(result==EVNC_LIVE_OK && !owner,"lease GPU close");
    require(evnc_test_budget_finish(budget,1)==0,"GPU tickets returned");
    printf("PASS automatic Native damage plan -> Vulkan WSI %ux%u crop=%u,%u pixels=%" PRIu64
        " bytes=%" PRIu64 " cpu_reserved=%" PRId64 "\n",w,h,ox,oy,pixels,stats.uploaded_bytes,required);
    checked(c,xcb_destroy_window_checked(c,window.id));
}

/* V4 real Lease -> packed staging -> one Vulkan region-list copy.
 * Keep final fused upload/draw and Android renderer selection for the next stage. */
struct sparse_fill {
    uint64_t capture, epoch, target;
    uint32_t capacity;
    struct evnc_gpu_chunk_v4 chunks[EVNC_GPU_MAX_CHUNKS_V4];
    uint32_t count, calls;
};
static int64_t fill_sparse(void *context,uint64_t version,uint32_t format,void *destination,size_t length) {
    struct sparse_fill *f=context;
    if (++f->calls!=1 || version!=f->target ||
            (format!=VK_FORMAT_B8G8R8A8_UNORM && format!=VK_FORMAT_R8G8B8A8_UNORM)) return -1;
    return evnc_gpu_lease_copy_v4(f->capture,f->epoch,version,f->capacity,f->chunks,f->count,
        destination,length,format==VK_FORMAT_B8G8R8A8_UNORM?0u:1u);
}
static uint32_t sparse_upload(struct evnc_vk_live_wsi *o, uint64_t capture, uint64_t epoch,
        uint64_t target, uint32_t capacity, uint64_t expected, bool seed, bool fused) {
    struct sparse_fill f={.capture=capture,.epoch=epoch,.target=target,.capacity=capacity};
    struct evnc_vk_batch_region regions[EVNC_VK_MAX_BATCH_REGIONS];
    uint32_t meta[2], batches=0;
    uint64_t total=0;
    for (;;) {
        int64_t n=evnc_gpu_lease_peek_v4(capture,epoch,target,capacity,f.chunks,EVNC_GPU_MAX_CHUNKS_V4,meta,2);
        require(n>=0 && n<=EVNC_VK_MAX_BATCH_REGIONS,"V4 peek count");
        if(!n)break;
        f.count=(uint32_t)n;f.calls=0;
        for(uint32_t i=0;i<f.count;++i){
            const struct evnc_gpu_chunk_v4 *r=&f.chunks[i];
            regions[i]=(struct evnc_vk_batch_region){r->x,r->y,r->width,r->height,r->offset};
        }
        struct evnc_vk_upload_batch batch={.regions=regions,.count=f.count,.bytes=meta[0]};
        ready(o);
        require(evnc_vk_live_commit(o)==EVNC_LIVE_INVALID,"no incomplete sparse commit");
        require(evnc_vk_live_frame(o,0)==EVNC_LIVE_INVALID,"no incomplete sparse draw");
        const uint32_t original=regions[0].offset;
        regions[0].offset=4;
        require(evnc_vk_live_upload_batch_fill(o,&batch,fill_sparse,&f)==EVNC_LIVE_INVALID && !f.calls,
            "bad packed offset rejected before fill");
        regions[0].offset=original;
        if(f.count>1){
            struct evnc_vk_batch_region saved=regions[1];
            regions[1].x=regions[0].x;regions[1].y=regions[0].y;
            require(evnc_vk_live_upload_batch_fill(o,&batch,fill_sparse,&f)==EVNC_LIVE_INVALID && !f.calls,
                "overlapping regions rejected before fill");
            regions[1]=saved;
        }
        require(evnc_vk_live_upload_fill(o,regions[0].x,regions[0].y,regions[0].width,regions[0].height,
            fill_sparse,&f)==EVNC_LIVE_INVALID && !f.calls,"V1 upload forbidden in V4 transaction");
        if (!meta[1])
            require(evnc_vk_live_finish_batch_fill(o,&batch,fill_sparse,&f)==EVNC_LIVE_INVALID && !f.calls,
                "incomplete fused batch rejected before fill");
        enum evnc_vk_live_result r=EVNC_LIVE_BUSY;
        for(int i=0;r==EVNC_LIVE_BUSY && i<10000;++i){
            r=fused && meta[1] ? evnc_vk_live_finish_batch_fill(o,&batch,fill_sparse,&f)
                : evnc_vk_live_upload_batch_fill(o,&batch,fill_sparse,&f);
            if(r==EVNC_LIVE_BUSY){require(!f.calls,"BUSY before V4 fill");pause_poll();}
        }
        require(r==EVNC_LIVE_OK && f.calls==1,"exact V4 batch copy and submit");
        total+=meta[0];++batches;
        require((meta[1]!=0)==(total==expected),"exact final sparse batch");
        if(!meta[1]){
            require(evnc_gpu_lease_ack_v4(capture,epoch,target,target)<0,"incomplete CPU copy ACK");
            ready(o);
        }
    }
    require(total==expected,"all planned bytes copied");
    if (!fused) {
        ready(o);
        require(evnc_vk_live_commit(o)==EVNC_LIVE_OK,"complete sparse transaction");
    }
    struct evnc_vk_upload_timing timing;
    evnc_vk_live_upload_timing(o,&timing);
    require(timing.valid && timing.fused==(uint32_t)fused && timing.chunks==batches
            && timing.fences==batches-(uint32_t)fused,
        "final fused batch removes exactly one standalone fence");
    if (fused) {
        struct evnc_vk_texture_stats stats;
        evnc_vk_live_texture_stats(o,&stats);
        require(!stats.transaction && stats.committed_version==target && stats.submitted_version==target,
            "fused batch publishes exact target after accepted present");
    }
    if(!seed) require(batches==1,"two distant regions share a single Vulkan submit");
    return batches;
}
static uint32_t worker_peeks,worker_copies;
static bool worker_tiled;
static int64_t worker_peek(uint64_t capture,uint64_t epoch,uint64_t target,uint32_t capacity,
        struct evnc_gpu_chunk_v4 *out,size_t count,uint32_t *meta,size_t fields) {
    ++worker_peeks;
    return evnc_gpu_lease_peek_v4(capture,epoch,target,capacity,out,count,meta,fields);
}
static int64_t worker_copy(uint64_t capture,uint64_t epoch,uint64_t target,uint32_t capacity,
        const struct evnc_gpu_chunk_v4 *in,size_t count,uint32_t *dst,size_t len,uint32_t format) {
    ++worker_copies;
    require(worker_tiled ? format==2 : format<=1,"owner selects exact V4 staging encoding");
    return evnc_gpu_lease_copy_v4(capture,epoch,target,capacity,in,count,dst,len,format);
}
static const struct evnc_sparse_bridge worker_bridge={
    evnc_gpu_lease_plan_v4,worker_peek,worker_copy,evnc_gpu_lease_ack_v4};
static uint32_t sparse_worker_upload(struct evnc_vk_live_wsi *o,struct evnc_sparse_lease *s,uint64_t capture) {
    require(!evnc_sparse_ack(s,&worker_bridge,o,capture),"worker rejects early ACK");
    require(evnc_sparse_advance(s,&worker_bridge,o,capture)==EVNC_LIVE_INVALID,"worker rejects upload before begin");
    require(evnc_sparse_begin(s,o,capture+1)==EVNC_LIVE_INVALID,"worker rejects foreign capture");
    int r=EVNC_LIVE_BUSY;
    for(int i=0;r==EVNC_LIVE_BUSY && i<10000;++i){
        r=evnc_sparse_begin(s,o,capture);if(r==EVNC_LIVE_BUSY)pause_poll();
    }
    require(r==EVNC_LIVE_OK,"worker begin");
    require(evnc_sparse_begin(s,o,capture)==EVNC_LIVE_INVALID,"worker rejects duplicate begin");
    worker_peeks=0;worker_copies=0;worker_tiled=evnc_vk_live_is_compute(o);
    evnc_vk_live_test_busy_batches(o,3);
    uint64_t original=s->remaining;
    for(int i=0;i<3;++i){
        require(evnc_sparse_advance(s,&worker_bridge,o,capture)==EVNC_LIVE_BUSY,"injected batch BUSY");
        require(s->remaining==original && s->batch.count && worker_peeks==1 &&
            worker_copies==(s->batch.final?1u:0u),
            "BUSY reuses preview and does not repeat the immutable final staging copy");
        require(evnc_sparse_advance(s,&worker_bridge,o,capture+1)==EVNC_LIVE_INVALID,
            "foreign capture never consumes cached preview");
    }
    uint32_t batches=0;
    for(int i=0;i<10000;++i){
        uint64_t before=s->remaining;
        r=evnc_sparse_advance(s,&worker_bridge,o,capture);
        if(r==EVNC_LIVE_BUSY){require(before==s->remaining,"worker BUSY does not advance");pause_poll();continue;}
        require(r==EVNC_LIVE_OK || r==EVNC_SPARSE_FINAL,"worker advance");
        require(evnc_vk_live_submission_pending(o),"accepted batch owns queue fence until poll");
        require(s->remaining<before,"worker advances exact bytes");
        ++batches;
        if(r==EVNC_SPARSE_FINAL)break;
    }
    require(r==EVNC_SPARSE_FINAL && !s->remaining && !s->batch.count && s->phase==EVNC_SPARSE_ACK,"worker complete");
    require(worker_peeks==batches && worker_copies==batches,"exactly one peek and copy per accepted batch");
    require(evnc_sparse_advance(s,&worker_bridge,o,capture)==EVNC_LIVE_INVALID,"worker rejects replay");
    struct evnc_vk_upload_timing timing;
    evnc_vk_live_upload_timing(o,&timing);
    require(timing.valid && timing.fused && timing.chunks==batches && timing.fences+1==batches,"worker fused timing");
    return batches;
}
static void run_sparse(xcb_connection_t *c,xcb_screen_t *screen,uint16_t w,uint16_t h,uint32_t capacity,uint32_t ox,uint32_t oy,unsigned mode) {
    const bool fused=mode!=0, worker_mode=mode>=2, compute=mode==3;
    struct evnc_sparse_lease worker={0};
    struct window window={c,xcb_generate_id(c)};
    checked(c,xcb_create_window_checked(c,XCB_COPY_FROM_PARENT,window.id,screen->root,0,0,w,h,0,
        XCB_WINDOW_CLASS_INPUT_OUTPUT,screen->root_visual,0,NULL));
    checked(c,xcb_map_window_checked(c,window.id));
    uint32_t sw=w+ox,sh=h+oy;
    const uint32_t tw=compute?64u:32u;
    int64_t required=evnc_frame_required(sw,sh,tw,32,0);
    require(required>0 && required<=160ll*MIB,"V4 CPU reservation");
    int64_t session=evnc_frame_create(42,1,1,sw,sh,tw,32,0,(size_t)required,64*MIB,1);
    require(session>0 && evnc_frame_begin(session)==0,"V4 source begin");
    raw_region(session,(struct region){0,0,sw,sh},ox,oy,false);
    require(evnc_frame_commit_auto(session)==1,"V4 seed version");
    struct evnc_vk_live_wsi *owner=NULL;
    int32_t vk=0;
    void *budget=evnc_test_compute_budget_new(1,compute && capacity==32*MIB);
    struct evnc_vk_memory_owner admission={budget,evnc_test_budget_reserve,evnc_test_budget_release};
    require((compute ? evnc_vk_live_open_compute_texture : evnc_vk_live_open_texture)
        (w,h,capacity,VK_KHR_XCB_SURFACE_EXTENSION_NAME,create_xcb,&window,NULL,
        &admission,&owner,&vk)==EVNC_VK_OK && owner,"V4 open");
    if (compute) capacity -= 1024;
    if (compute) require(evnc_vk_live_begin(owner,0,1,1)==EVNC_LIVE_INVALID,"compute is V4 only");
    const uint64_t epoch=23;
    int64_t plan[EVNC_GPU_PLAN_FIELDS_V4];
    int64_t capture=evnc_frame_acquire(session,72);
    require(capture>0 && (worker_mode ? evnc_sparse_plan(&worker,&worker_bridge,owner,capture,epoch,capacity,ox,oy,w,h,0,plan)
        : evnc_gpu_lease_plan_v4(capture,epoch,0,ox,oy,w,h,0,0,plan,EVNC_GPU_PLAN_FIELDS_V4))==2 &&
        plan[0]==0 && plan[1]==1 && plan[2]==(int64_t)w*h*4 && plan[3]==1,"V4 exact seed");
    require(evnc_vk_live_begin_batch(owner,0,1,1,(uint64_t)plan[2]-4)==EVNC_LIVE_INVALID,"short seed budget");
    if(worker_mode) require(worker.source_bytes==worker.planned_bytes &&
        worker.planned_bytes==(uint32_t)plan[2] && worker.bounding_bytes==worker.planned_bytes &&
        worker.region_count==1,"V4 exact source seed evidence");
    else require(plan[8]==plan[2],"V4 direct source seed evidence");
    uint32_t seed_batches;
    if(worker_mode)seed_batches=sparse_worker_upload(owner,&worker,capture);
    else {
        require(evnc_vk_live_begin_batch(owner,0,1,1,(uint64_t)plan[2])==EVNC_LIVE_OK,"V4 begin seed");
        seed_batches=sparse_upload(owner,capture,epoch,1,capacity,(uint64_t)plan[2],true,fused);
    }
    if (compute && w==3840 && h==2160) {
        require(seed_batches==(capacity>=plan[2]?1u:2u),"UHD compute seed batch count");
    }
    struct region changes[2]={{1,1,7,9},{w-12,h-13,7,9}};
    uint64_t pixels=verify_regions(owner,w,h,changes,2,false,fused,compute);
    struct evnc_vk_texture_stats stats;
    evnc_vk_live_texture_stats(owner,&stats);
    require((worker_mode ? evnc_sparse_ack(&worker,&worker_bridge,owner,capture)
        : evnc_gpu_lease_ack_v4(capture,epoch,stats.committed_version,stats.submitted_version)==0) &&
        evnc_frame_finish(capture,1)==0,"V4 seed ACK after present");
    for(uint32_t i=0;i<2;++i){
        struct region a=changes[i];a.x+=ox;a.y+=oy;
        require(evnc_frame_begin(session)==0,"V4 source delta begin");
        raw_region(session,a,ox,oy,true);
        require(evnc_frame_commit_auto(session)==2+i,"V4 skipped source version");
    }
    capture=evnc_frame_acquire(session,72);
    require(capture>0 && (worker_mode ? evnc_sparse_plan(&worker,&worker_bridge,owner,capture,epoch,capacity,ox,oy,w,h,0,plan)
        : evnc_gpu_lease_plan_v4(capture,epoch,1,ox,oy,w,h,0,0,plan,EVNC_GPU_PLAN_FIELDS_V4))==1 &&
        plan[0]==1 && plan[1]==3 && plan[3]>=2 && plan[2]<plan[4],"V4 sparse skipped versions");
    uint64_t delta=(uint64_t)plan[2], bounds=(uint64_t)plan[4];
    uint64_t source=worker_mode?worker.source_bytes:(uint64_t)plan[8];
    require(source>0 && source<=delta && delta<bounds,"V4 conservative source vs merged bytes");
    if(worker_mode) require(worker.planned_bytes==delta && worker.bounding_bytes==bounds &&
        worker.region_count==(uint32_t)plan[3],"V4 retained exact plan evidence");
    uint32_t delta_batches;
    if(worker_mode)delta_batches=sparse_worker_upload(owner,&worker,capture);
    else {
        require(evnc_vk_live_begin_batch(owner,1,3,0,delta)==EVNC_LIVE_OK,"V4 begin delta");
        delta_batches=sparse_upload(owner,capture,epoch,3,capacity,delta,false,fused);
    }
    require(delta_batches==1,"one sparse delta batch");
    if (compute) {
        struct evnc_vk_upload_timing timing;
        evnc_vk_live_upload_timing(owner,&timing);
        require(evnc_vk_live_test_texture_layout(owner)==VK_IMAGE_LAYOUT_GENERAL
            && timing.compute_chunks==timing.chunks && timing.compute_fixed_draws==1
            && !timing.record_begin_ns && !timing.record_draw_ns && !timing.record_end_ns
            && !timing.transfer_api.valid && !timing.record_cache_hits && !timing.record_cache_builds,
            "compute uses immutable dispatch, not transfer cache");
    }
    pixels+=verify_regions(owner,w,h,changes,2,true,fused,compute);
    evnc_vk_live_texture_stats(owner,&stats);
    require(stats.committed_version==3 && stats.submitted_version==3 &&
        stats.uploaded_bytes==(uint64_t)w*h*4+delta,"exact V4 submitted version and bytes");
    require((worker_mode ? evnc_sparse_ack(&worker,&worker_bridge,owner,capture)
        : evnc_gpu_lease_ack_v4(capture,epoch,3,3)==0) && evnc_frame_finish(capture,1)==0,"V4 delta ACK");
    capture=evnc_frame_acquire(session,72);
    require(capture>0 && (worker_mode ? evnc_sparse_plan(&worker,&worker_bridge,owner,capture,epoch,capacity,ox,oy,w,h,0,plan)
        : evnc_gpu_lease_plan_v4(capture,epoch,3,ox,oy,w,h,0,0,plan,EVNC_GPU_PLAN_FIELDS_V4))==0 &&
        (worker_mode ? (!worker.source_bytes && !worker.planned_bytes && !worker.bounding_bytes &&
            !worker.region_count && evnc_sparse_ack(&worker,&worker_bridge,owner,capture))
        : (plan[8]==0 && evnc_gpu_lease_ack_v4(capture,epoch,3,3)==0)) &&
        evnc_frame_finish(capture,1)==0,"V4 unchanged no upload or damage evidence");
    require(evnc_frame_close(session)==0,"V4 source closed");
    evnc_vk_live_retire(owner);
    enum evnc_vk_live_result r=EVNC_LIVE_BUSY;
    for(int i=0;r==EVNC_LIVE_BUSY && i<10000;++i){
        r=evnc_vk_live_close(&owner);if(r==EVNC_LIVE_BUSY)pause_poll();
    }
    require(r==EVNC_LIVE_OK && !owner && evnc_test_budget_finish(budget,1)==0,"V4 retirement and budget");
    checked(c,xcb_destroy_window_checked(c,window.id));
    printf("PASS V4 real sparse batch %ux%u crop=%u,%u pixels=%" PRIu64
        " seedBatches=%u deltaBatches=%u deltaBytes=%" PRIu64 " boundingBytes=%" PRIu64 " fused=%u worker=%u compute=%u\n",
        w,h,ox,oy,pixels,seed_batches,delta_batches,delta,bounds,(unsigned)fused,(unsigned)worker_mode,(unsigned)compute);
}

struct rotation_fill {
    struct region area;
    uint64_t version;
    bool updated;
    unsigned calls;
    struct evnc_vk_tile_grid grid;
};
static int64_t fill_rotation(void *context, uint64_t version, uint32_t format, void *destination, size_t length) {
    struct rotation_fill *f=context;
    struct region a=f->area;
    require(++f->calls==1 && version==f->version && length==(size_t)a.w*a.h*4,
        "rotation final fill exactly once with target version and extent");
    uint8_t *dst=destination;
    if (f->grid.width) {
        require(format==VK_FORMAT_B8G8R8A8_UNORM && evnc_vk_tile_grid_valid(f->grid),"rotation tiled BGRA");
        const uint32_t tw=f->grid.width,th=f->grid.height;
        const uint32_t px=f->grid.phase&65535u,py=f->grid.phase>>16;
        for(uint32_t y=0;y<a.h;) {
            uint32_t rows=th-((py+a.y+y)&(th-1));
            if(rows>a.h-y) rows=a.h-y;
            for(uint32_t x=0;x<a.w;) {
                uint32_t cols=tw-((px+a.x+x)&(tw-1));
                if(cols>a.w-x) cols=a.w-x;
                for(uint32_t dy=0;dy<rows;++dy) for(uint32_t dx=0;dx<cols;++dx) {
                    pixel(a.x+x+dx,a.y+y+dy,f->updated,format,dst);
                    dst+=4;
                }
                x+=cols;
            }
            y+=rows;
        }
        require(dst==(uint8_t*)destination+length,"rotation exact tiled bytes");
    } else {
        for(uint32_t y=0;y<a.h;++y) for(uint32_t x=0;x<a.w;++x)
            pixel(a.x+x,a.y+y,f->updated,format,dst+((size_t)y*a.w+x)*4);
    }
    return (int64_t)length;
}

/* The ordered offsets are significant even when total byte counts match. */
struct cache_regions_fill {
    const struct evnc_vk_upload_batch *batch;
    uint64_t target;
    bool updated;
    unsigned calls;
};
static int64_t fill_cache_regions(void *context, uint64_t version, uint32_t format,
        void *destination, size_t length) {
    struct cache_regions_fill *f=context;
    require(++f->calls==1 && version==f->target && length==f->batch->bytes,
        "cache multi-region fill exactly once");
    uint8_t *dst=destination;
    for(uint32_t i=0;i<f->batch->count;++i) {
        const struct evnc_vk_batch_region *r=&f->batch->regions[i];
        for(uint32_t y=0;y<r->height;++y) for(uint32_t x=0;x<r->width;++x)
            pixel(r->x+x,r->y+y,f->updated,format,
                dst+r->offset+((size_t)y*r->width+x)*4);
    }
    return (int64_t)length;
}
static void submit_cache_regions(struct evnc_vk_live_wsi *owner, uint64_t target,
        const struct evnc_vk_upload_batch *batch, bool updated, bool final) {
    struct cache_regions_fill f={.batch=batch,.target=target,.updated=updated};
    enum evnc_vk_live_result r=EVNC_LIVE_BUSY;
    for(int n=0;r==EVNC_LIVE_BUSY && n<10000;++n) {
        r=final?evnc_vk_live_finish_batch_fill(owner,batch,fill_cache_regions,&f)
            :evnc_vk_live_upload_batch_fill(owner,batch,fill_cache_regions,&f);
        if(r==EVNC_LIVE_BUSY){require(!f.calls,"cache multi-region BUSY before fill");pause_poll();}
    }
    require(r==EVNC_LIVE_OK && f.calls==1,"cache multi-region submit");
}
/* Same destination coverage, same byte count, different ordered geometry
 * and old image layouts. A cache key cannot ignore either dimension.
 * Start after a full baseline restored to the unmodified pattern. */
static void run_cache_keys(struct evnc_vk_live_wsi *owner, uint32_t w, uint32_t h) {
    const struct region changes[3]={{11,19,23,17},{45,19,23,17},{81,33,19,11}};
    const uint32_t bytes=23*17*4, prefix_bytes=19*11*4;
    for(unsigned phase=10;phase<=20;++phase) {
        const bool prefixed=phase>=15 && phase<=17;
        const bool updated=phase%2==0;
        const unsigned first=phase==13?1u:0u, second=1-first;
        const struct region a=changes[first], b=changes[second], c=changes[2];
        const struct evnc_vk_batch_region regions[2]={
            {a.x,a.y,a.w,a.h,0},{b.x,b.y,b.w,b.h,bytes}};
        const struct evnc_vk_upload_batch batch={.regions=regions,.count=2,.bytes=bytes*2};
        const struct evnc_vk_batch_region prefix={c.x,c.y,c.w,c.h,0};
        const struct evnc_vk_upload_batch prefix_batch={.regions=&prefix,.count=1,.bytes=prefix_bytes};
        ready(owner);
        require(evnc_vk_live_begin_batch(owner,phase,phase+1,0,
            bytes*2+(prefixed?prefix_bytes:0))==EVNC_LIVE_OK,"cache key begin");
        if(prefixed)submit_cache_regions(owner,phase+1,&prefix_batch,updated,false);
        submit_cache_regions(owner,phase+1,&batch,updated,true);
        struct evnc_vk_upload_timing timing;
        evnc_vk_live_upload_timing(owner,&timing);
        /* 10/11/12: probation/build/hit for two regions. 13: order miss.
         * 14: hot ordered key survives. 15: layout miss, prefix miss.
         * 16/17: both roles build/hit. 18: layout mismatch again.
         * 19/20: single-batch role rebuild/hit. */
        const uint64_t builds=phase==16?2u:(phase==11||phase==19?1u:0u);
        const uint64_t hits=phase==17?2u:(phase==12||phase==14||phase==20?1u:0u);
        if(!timing.valid || timing.record_cache_builds!=builds || timing.record_cache_hits!=hits)
            fprintf(stderr,"cache keys phase=%u size=%ux%u valid=%u builds=%" PRIu64
                "/%" PRIu64 " hits=%" PRIu64 "/%" PRIu64 "\n",phase,w,h,timing.valid,
                timing.record_cache_builds,builds,timing.record_cache_hits,hits);
        require(timing.valid && timing.record_cache_builds==builds
            && timing.record_cache_hits==hits,"cache keys exact order/layout counters");
        require(timing.transfer_api.valid && timing.transfer_api.copy_calls==timing.chunks-hits
            && timing.transfer_api.to_transfer_calls==timing.transfer_api.copy_calls
            && timing.transfer_api.to_sample_calls==(phase==12||phase==14||phase==17||phase==20?0u:1u),
            "multi-region actual recording call attribution");
        require(verify_regions(owner,w,h,changes,prefixed?3u:2u,updated,true,false)==(uint64_t)w*h,
            "cache key ordered multi-region pixel oracle");
    }
    printf("PASS adaptive transfer exact ordered offsets/layout keys %ux%u\n",w,h);
}
/* Two fixed bands exercise cold recording, exact replay with different pixels,
 * then an arbitrary sparse delta. Every readback still uses the real shader. */
static void run_dense_cache(xcb_connection_t *c, xcb_screen_t *screen,
        uint16_t w, uint16_t h, uint32_t capacity) {
    const uint32_t split=capacity/(w*4u);
    struct window window={c,xcb_generate_id(c)};
    checked(c,xcb_create_window_checked(c,XCB_COPY_FROM_PARENT,window.id,screen->root,0,0,w,h,0,
        XCB_WINDOW_CLASS_INPUT_OUTPUT,screen->root_visual,0,NULL));
    checked(c,xcb_map_window_checked(c,window.id));
    void *budget=evnc_test_budget_new(1);
    struct evnc_vk_memory_owner admission={budget,evnc_test_budget_reserve,evnc_test_budget_release};
    struct evnc_vk_live_wsi *owner=NULL;
    int32_t vk=0;
    require(evnc_vk_live_open_texture(w,h,capacity,VK_KHR_XCB_SURFACE_EXTENSION_NAME,create_xcb,&window,NULL,
        &admission,&owner,&vk)==EVNC_VK_OK,"dense cache open");
    const struct region a={11,19,23,17}, b={45,19,23,17};
    for (unsigned phase=0;phase<10;++phase) {
        /* Sparse A: miss, promotion, hit. B has equal bytes but different
         * geometry and must not evict A on one observation. Then dense
         * geometry reclaims its role. Every phase changes or verifies pixels. */
        const bool sparse=phase>=3 && phase<=7;
        const bool updated=phase==1 || phase==3 || phase==5 || phase==8;
        struct region changed=sparse?(phase==6?b:a):(struct region){0,0,w,h};
        ready(owner);
        require(evnc_vk_live_begin_batch(owner,phase,phase+1,phase==0,(uint64_t)changed.w*changed.h*4)
            ==EVNC_LIVE_OK,"dense cache begin");
        for (unsigned i=0;i<(sparse?1u:2u);++i) {
            struct region area=sparse?changed:(struct region){0,i?split:0,w,i?h-split:split};
            struct rotation_fill f={.area=area,.version=phase+1,.updated=updated};
            struct evnc_vk_batch_region region={area.x,area.y,area.w,area.h,0};
            struct evnc_vk_upload_batch batch={.regions=&region,.count=1,.bytes=area.w*area.h*4};
            enum evnc_vk_live_result r=EVNC_LIVE_BUSY;
            const bool final=sparse || i==1;
            for (int n=0;r==EVNC_LIVE_BUSY && n<10000;++n) {
                r=final?evnc_vk_live_finish_batch_fill(owner,&batch,fill_rotation,&f)
                    :evnc_vk_live_upload_batch_fill(owner,&batch,fill_rotation,&f);
                if(r==EVNC_LIVE_BUSY){require(!f.calls,"dense BUSY before fill");pause_poll();}
            }
            require(r==EVNC_LIVE_OK && f.calls==1,"dense exact submit");
        }
        struct evnc_vk_upload_timing timing;
        evnc_vk_live_upload_timing(owner,&timing);
        const uint64_t builds=phase==1?2u:(phase==4||phase==8?1u:0u);
        const uint64_t hits=phase==2||phase==9?2u:(phase==5||phase==7||phase==8?1u:0u);
        if (!timing.valid || timing.record_cache_builds!=builds || timing.record_cache_hits!=hits)
            fprintf(stderr,"transfer cache phase=%u size=%ux%u valid=%u builds=%" PRIu64
                "/%" PRIu64 " hits=%" PRIu64 "/%" PRIu64 "\n",phase,w,h,timing.valid,
                timing.record_cache_builds,builds,timing.record_cache_hits,hits);
        require(timing.valid && timing.record_cache_builds==builds
            && timing.record_cache_hits==hits,"transfer cache exact cold/promotion/reuse/miss counters");
        require(timing.transfer_api.valid && timing.transfer_api.copy_calls==timing.chunks-hits
            && timing.transfer_api.to_transfer_calls==timing.transfer_api.copy_calls
            && timing.transfer_api.to_sample_calls==(phase==2||phase==5||phase==7||phase==9?0u:1u),
            "dense/sparse actual recording call attribution");
        /* B is already unmodified, so phase 6 must preserve changed A. */
        struct region expected=phase==6?a:changed;
        require(verify_regions(owner,w,h,&expected,1,updated||phase==6,true,false)==(uint64_t)w*h,"transfer replay pixels");
    }
    run_cache_keys(owner,w,h);
    evnc_vk_live_retire(owner);
    enum evnc_vk_live_result r=EVNC_LIVE_BUSY;
    for(int i=0;r==EVNC_LIVE_BUSY && i<10000;++i){r=evnc_vk_live_close(&owner);if(r==EVNC_LIVE_BUSY)pause_poll();}
    require(r==EVNC_LIVE_OK && !owner && evnc_test_budget_finish(budget,1)==0,"dense cache retirement");
    checked(c,xcb_destroy_window_checked(c,window.id));
    printf("PASS exact adaptive transfer cache cold/promotion/reuse/sparse pixel oracle %ux%u\n",w,h);
}

/* Real shader readback; independent forward coordinate oracle for an
 * asymmetric, non-square texture and a subsequent partial update.
 * Exercise the first fused frame itself, not a later corrective redraw. */
static void rotation_compute_band(struct evnc_vk_live_wsi *owner, struct region area,
        uint64_t version, bool updated, bool final) {
    const struct evnc_vk_batch_region region={area.x,area.y,area.w,area.h,0};
    const struct evnc_vk_tile_grid grid={64,32,7u|(11u<<16)};
    const struct evnc_vk_upload_batch batch={.regions=&region,.count=1,.bytes=area.w*area.h*4,.grid=grid};
    struct rotation_fill f={.area=area,.version=version,.updated=updated,.grid=grid};
    struct evnc_vk_upload_batch bad=batch;
    bad.grid.width=0;
    ready(owner);
    require(evnc_vk_live_upload_batch_fill(owner,&bad,fill_rotation,&f)==EVNC_LIVE_INVALID && !f.calls,
        "missing Compute grid rejected before fill");
    enum evnc_vk_live_result r=EVNC_LIVE_BUSY;
    for (int i=0;r==EVNC_LIVE_BUSY && i<10000;++i) {
        r=final ? evnc_vk_live_finish_batch_fill(owner,&batch,fill_rotation,&f)
                : evnc_vk_live_upload_batch_fill(owner,&batch,fill_rotation,&f);
        if (r==EVNC_LIVE_BUSY) {
            require(!f.calls,"compute rotation BUSY before fill");
            pause_poll();
        }
    }
    require(r==EVNC_LIVE_OK && f.calls==1,"compute rotation exact batch");
}
static void run_rotation(xcb_connection_t *c, xcb_screen_t *screen, VkSurfaceTransformFlagBitsKHR transform, bool fused, bool compute) {
    const uint32_t w=127, h=73;
    bool quarter=transform==VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR || transform==VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR;
    uint32_t dw=quarter?h:w, dh=quarter?w:h;
    struct window window={c,xcb_generate_id(c)};
    checked(c,xcb_create_window_checked(c,XCB_COPY_FROM_PARENT,window.id,screen->root,0,0,
        (uint16_t)dw,(uint16_t)dh,0,XCB_WINDOW_CLASS_INPUT_OUTPUT,screen->root_visual,0,NULL));
    checked(c,xcb_map_window_checked(c,window.id));
    const uint64_t capacity=64*1024;
    void *budget=evnc_test_budget_new(1);
    struct evnc_vk_memory_owner admission={budget,evnc_test_budget_reserve,evnc_test_budget_release};
    struct evnc_vk_live_wsi *owner=NULL;
    int32_t vk=0;
    require(evnc_vk_live_test_open_rotated_texture(w,h,capacity,VK_KHR_XCB_SURFACE_EXTENSION_NAME,
        create_xcb,&window,&admission,transform,compute,&owner,&vk)==EVNC_VK_OK,"rotated texture open");
    uint8_t *scratch=malloc(capacity);
    uint8_t *expected=malloc((size_t)dw*dh*4);
    require(scratch && expected,"rotation scratch");
    struct evnc_vk_texture_stats stats;
    evnc_vk_live_texture_stats(owner,&stats);
    struct evnc_vk_live_geometry geometry;
    evnc_vk_live_geometry(owner,&geometry);
    require(geometry.texture_width==w && geometry.texture_height==h
        && geometry.surface_width==dw && geometry.surface_height==dh
        && geometry.swapchain_width==dw && geometry.swapchain_height==dh
        && geometry.current_transform==geometry.pre_transform
        && geometry.shader_transform==(uint32_t)transform,"exact rotation geometry evidence");
    if (compute) {
        /* A partial, deliberately different seed must never be sampled.
         * Reuse GENERAL command after abort and restore every pixel. */
        require(evnc_vk_live_begin_batch(owner,0,1,1,(uint64_t)w*h*4)==EVNC_LIVE_OK,"compute seed begin");
        rotation_compute_band(owner,(struct region){0,0,w,h/2},1,true,false);
        ready(owner);
        require(evnc_vk_live_abort(owner)==EVNC_LIVE_OK && evnc_vk_live_frame(owner,0)==EVNC_LIVE_INVALID,
            "compute abort prohibits partial display");
        require(evnc_vk_live_begin_batch(owner,0,1,1,(uint64_t)w*h*4)==EVNC_LIVE_OK,"compute reseed begin");
        rotation_compute_band(owner,(struct region){0,0,w,h/2},1,false,false);
    } else if (!fused) seed(owner,scratch,capacity,w,h,stats.format,1);
    else {
        require(evnc_vk_live_begin(owner,0,1,1)==EVNC_LIVE_OK,"rotation fused seed begin");
        struct rotation_fill incomplete={.area={0,0,w,h/2},.version=1};
        require(evnc_vk_live_finish_fill(owner,0,0,w,h/2,fill_rotation,&incomplete)==EVNC_LIVE_INVALID
            && !incomplete.calls,"rotation incomplete final rejected before fill");
        upload(owner,scratch,capacity,incomplete.area,stats.format,false);
    }
    for (unsigned phase=0;phase<2;++phase) {
        const struct region changed={11,19,23,17};
        if (phase) {
            if (compute) {
                require(evnc_vk_live_begin_batch(owner,1,2,0,(uint64_t)changed.w*changed.h*4)==EVNC_LIVE_OK,
                    "rotation compute delta begin");
            } else require(evnc_vk_live_begin(owner,1,2,0)==EVNC_LIVE_OK,"rotation delta begin");
            if (!fused) {
                upload(owner,scratch,capacity,changed,stats.format,true);
                require(evnc_vk_live_commit(owner)==EVNC_LIVE_OK,"rotation delta commit");
            }
        }
        enum evnc_vk_live_result r=EVNC_LIVE_BUSY;
        if (compute) {
            rotation_compute_band(owner,phase?changed:(struct region){0,h/2,w,h-h/2},phase+1,phase!=0,true);
            r=EVNC_LIVE_OK;
            evnc_vk_live_texture_stats(owner,&stats);
            require(stats.committed_version==phase+1 && stats.submitted_version==phase+1
                && evnc_vk_live_test_texture_layout(owner)==VK_IMAGE_LAYOUT_GENERAL,
                "compute rotation versions and layout");
        } else if (fused) {
            struct rotation_fill f={.area=phase?changed:(struct region){0,h/2,w,h-h/2},
                .version=phase+1,.updated=phase!=0};
            for (int i=0;r==EVNC_LIVE_BUSY && i<10000;++i) {
                r=evnc_vk_live_finish_fill(owner,f.area.x,f.area.y,f.area.w,f.area.h,fill_rotation,&f);
                if (r==EVNC_LIVE_BUSY) {
                    require(!f.calls,"rotation BUSY cannot fill staging");
                    pause_poll();
                }
            }
            require(r==EVNC_LIVE_OK && f.calls==1,"rotation fused first submit");
            evnc_vk_live_texture_stats(owner,&stats);
            require(stats.committed_version==phase+1 && stats.submitted_version==phase+1
                && evnc_vk_live_test_texture_layout(owner)==VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                "rotation fused versions and layout published");
        }
        struct evnc_vk_upload_timing timing;
        evnc_vk_live_upload_timing(owner,&timing);
        require(timing.valid && timing.fused==(uint32_t)fused
            && timing.chunks==(fused && !phase?2u:1u)
            && timing.fences==timing.chunks-(uint32_t)fused,"transaction-scoped upload timing");
        if (compute) require(timing.compute_chunks==timing.chunks && timing.compute_fixed_draws==1,
            "rotation fixed compute and draw proof");
        printf("PASS upload attribution chunks=%" PRIu64 " fences=%" PRIu64
            " fill=%" PRIu64 " flush=%" PRIu64 " record=%" PRIu64 " submit=%" PRIu64
            " fenceObserved=%" PRIu64 " ns\n",timing.chunks,timing.fences,
            timing.fill_ns,timing.flush_ns,timing.record_ns,timing.submit_ns,timing.fence_observed_ns);
        for (int i=0;r==EVNC_LIVE_BUSY && i<10000;++i) {
            r=evnc_vk_live_frame(owner,0);
            if (r==EVNC_LIVE_BUSY) pause_poll();
        }
        require(r==EVNC_LIVE_OK,"rotation submit");
        const uint8_t *pixels=NULL;
        uint32_t y=0,rows=0,format=0;
        r=EVNC_LIVE_BUSY;
        for (int i=0;r==EVNC_LIVE_BUSY && i<10000;++i) {
            r=evnc_vk_live_test_readback(owner,&pixels,&y,&rows,&format);
            if (r==EVNC_LIVE_BUSY) pause_poll();
        }
        require(r==EVNC_LIVE_OK && pixels && y==0 && rows==dh,"rotated extent readback");
        for (uint32_t sy=0;sy<h;++sy) for (uint32_t x=0;x<w;++x) {
            uint32_t dx=x,dy=sy;
            if (transform==VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR) {dx=h-1-sy;dy=x;}
            else if (transform==VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR) {dx=w-1-x;dy=h-1-sy;}
            else if (transform==VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR) {dx=sy;dy=w-1-x;}
            pixel(x,sy,phase && contains(changed,x,sy),format,expected+((size_t)dy*dw+dx)*4);
        }
        require(!memcmp(pixels,expected,(size_t)dw*dh*4),"every rotated output pixel");
    }
    free(expected);free(scratch);
    evnc_vk_live_retire(owner);
    enum evnc_vk_live_result r=EVNC_LIVE_BUSY;
    for(int i=0;r==EVNC_LIVE_BUSY && i<10000;++i){
        r=evnc_vk_live_close(&owner);
        if(r==EVNC_LIVE_BUSY)pause_poll();
    }
    require(r==EVNC_LIVE_OK && !owner,"rotation close");
    require(evnc_test_budget_finish(budget,1)==0,"rotation budget released");
    checked(c,xcb_destroy_window_checked(c,window.id));
    printf("PASS GPU pre-rotation transform=%u logical=%ux%u swapchain=%ux%u seed+delta fused=%u compute=%u\n",
        (unsigned)transform,w,h,dw,dh,(unsigned)fused,(unsigned)compute);
}

static int64_t fill_quadrants(void *context, uint64_t version, uint32_t format, void *destination, size_t length) {
    const uint32_t *dims = context;
    const uint32_t w = dims[0], h = dims[1];
    const size_t expected = (size_t)w * h * 4;
    if (version != 1 || length != expected) return -1;
    uint8_t *out = destination;
    /* Tile-major (64x32) layout with zero crop phase for Compute upload. */
    const uint32_t tw = 64, th = 32;
    size_t pos = 0;
    for (uint32_t ty = 0; ty < h; ty += th) {
        uint32_t bh = h - ty < th ? h - ty : th;
        for (uint32_t tx = 0; tx < w; tx += tw) {
            uint32_t bw = w - tx < tw ? w - tx : tw;
            for (uint32_t dy = 0; dy < bh; ++dy) {
                uint32_t y = ty + dy;
                for (uint32_t dx = 0; dx < bw; ++dx) {
                    uint32_t x = tx + dx;
                    uint8_t r = x < w / 2 ? 0x20 : 0xd0;
                    uint8_t g = y < h / 2 ? 0x40 : 0xb0;
                    uint8_t b = ((x < w / 2) != (y < h / 2)) ? 0x90 : 0x30;
                    if (format == VK_FORMAT_B8G8R8A8_UNORM || format == 2u) {
                        out[pos] = b; out[pos + 1] = g; out[pos + 2] = r; out[pos + 3] = 0xff;
                    } else {
                        out[pos] = r; out[pos + 1] = g; out[pos + 2] = b; out[pos + 3] = 0xff;
                    }
                    pos += 4;
                }
            }
        }
    }
    return (int64_t)pos;
}

static void run_sized_smooth(xcb_connection_t *c, xcb_screen_t *screen) {
    const uint32_t tw = 320, th = 180, ww = 160, wh = 90;
    struct window window = {c, xcb_generate_id(c)};
    checked(c, xcb_create_window_checked(c, XCB_COPY_FROM_PARENT, window.id, screen->root, 0, 0,
        (uint16_t)ww, (uint16_t)wh, 0, XCB_WINDOW_CLASS_INPUT_OUTPUT, screen->root_visual, 0, NULL));
    checked(c, xcb_map_window_checked(c, window.id));
    const uint64_t capacity = 512 * 1024;
    void *budget = evnc_test_budget_new(1);
    struct evnc_vk_memory_owner admission = {budget, evnc_test_budget_reserve, evnc_test_budget_release};
    struct evnc_vk_live_wsi *owner = NULL;
    int32_t vk = 0;
    require(evnc_vk_live_open_sized_texture(tw, th, tw + 1, wh, capacity, true,
        VK_KHR_XCB_SURFACE_EXTENSION_NAME, create_xcb, &window, NULL, &admission, &owner, &vk)
        == EVNC_VK_INVALID_ARGUMENT && !owner, "reject window larger than texture");
    require(evnc_vk_live_open_sized_texture(tw, th, ww, wh, capacity, true,
        VK_KHR_XCB_SURFACE_EXTENSION_NAME, create_xcb, &window, NULL, &admission, &owner, &vk)
        == EVNC_VK_OK && owner, "sized smooth compute texture open");
    struct evnc_vk_live_geometry geometry;
    evnc_vk_live_geometry(owner, &geometry);
    require(geometry.texture_width == tw && geometry.texture_height == th
        && geometry.surface_width == ww && geometry.surface_height == wh
        && geometry.swapchain_width == ww && geometry.swapchain_height == wh,
        "sized smooth texture and swapchain geometry");
    require(evnc_vk_live_begin_batch(owner, 0, 1, 1, (uint64_t)tw * th * 4) == EVNC_LIVE_OK,
        "sized smooth seed begin");
    const struct evnc_vk_batch_region region = {0, 0, tw, th, 0};
    const struct evnc_vk_tile_grid grid = {64, 32, 0};
    const struct evnc_vk_upload_batch batch = {.regions = &region, .count = 1, .bytes = tw * th * 4, .grid = grid};
    require(evnc_vk_live_frame(owner, 0) == EVNC_LIVE_INVALID,
            "sized smooth cannot present an in-progress seed");
    uint32_t dims[2] = {tw, th};
    enum evnc_vk_live_result r = EVNC_LIVE_BUSY;
    for (int i = 0; r == EVNC_LIVE_BUSY && i < 10000; ++i) {
        r = evnc_vk_live_finish_batch_fill(owner, &batch, fill_quadrants, dims);
        if (r == EVNC_LIVE_BUSY) pause_poll();
    }
    require(r == EVNC_LIVE_OK, "sized smooth finish batch");
    const uint8_t *pixels = NULL;
    uint32_t y = 0, rows = 0, format = 0;
    r = EVNC_LIVE_BUSY;
    for (int i = 0; r == EVNC_LIVE_BUSY && i < 10000; ++i) {
        r = evnc_vk_live_test_readback(owner, &pixels, &y, &rows, &format);
        if (r == EVNC_LIVE_BUSY) pause_poll();
    }
    require(r == EVNC_LIVE_OK && pixels && y == 0 && rows == wh, "sized smooth readback extent");
    for (uint32_t sy = 0; sy < wh; ++sy) {
        if (sy == wh / 2 - 1 || sy == wh / 2) continue;
        for (uint32_t sx = 0; sx < ww; ++sx) {
            if (sx == ww / 2 - 1 || sx == ww / 2) continue;
            uint8_t exp_r = sx < ww / 2 ? 0x20 : 0xd0;
            uint8_t exp_g = sy < wh / 2 ? 0x40 : 0xb0;
            uint8_t exp_b = ((sx < ww / 2) != (sy < wh / 2)) ? 0x90 : 0x30;
            uint8_t expected[4];
            if (format == VK_FORMAT_B8G8R8A8_UNORM) {
                expected[0] = exp_b; expected[1] = exp_g; expected[2] = exp_r; expected[3] = 0xff;
            } else {
                expected[0] = exp_r; expected[1] = exp_g; expected[2] = exp_b; expected[3] = 0xff;
            }
            require(memcmp(pixels + ((size_t)sy * ww + sx) * 4, expected, 4) == 0,
                "sized smooth downscaled quadrant pixel");
        }
    }
    /* Same-version forced seed rebuild (manual refresh / probe snapshot on static frame)
     * must succeed without retiring the Vulkan owner, while same-version delta stays rejected. */
    require(evnc_vk_live_begin_batch(owner, 1, 1, 0, (uint64_t)tw * th * 4) == EVNC_LIVE_INVALID,
        "reject same-version delta");
    require(evnc_vk_live_begin_batch(owner, 0, 1, 1, (uint64_t)tw * th * 4) == EVNC_LIVE_OK,
        "allow same-version forced seed rebuild");
    r = EVNC_LIVE_BUSY;
    for (int i = 0; r == EVNC_LIVE_BUSY && i < 10000; ++i) {
        r = evnc_vk_live_finish_batch_fill(owner, &batch, fill_quadrants, dims);
        if (r == EVNC_LIVE_BUSY) pause_poll();
    }
    require(r == EVNC_LIVE_OK, "same-version forced seed finish");
    r = EVNC_LIVE_BUSY;
    for (int i = 0; r == EVNC_LIVE_BUSY && i < 10000; ++i) {
        r = evnc_vk_live_test_readback(owner, &pixels, &y, &rows, &format);
        if (r == EVNC_LIVE_BUSY) pause_poll();
    }
    require(r == EVNC_LIVE_OK && pixels && y == 0 && rows == wh, "same-version seed readback");
    evnc_vk_live_retire(owner);
    r = EVNC_LIVE_BUSY;
    for (int i = 0; r == EVNC_LIVE_BUSY && i < 10000; ++i) {
        r = evnc_vk_live_close(&owner);
        if (r == EVNC_LIVE_BUSY) pause_poll();
    }
    require(r == EVNC_LIVE_OK && !owner, "sized smooth close");
    require(evnc_test_budget_finish(budget, 1) == 0, "sized smooth budget released");
    checked(c, xcb_destroy_window_checked(c, window.id));
    printf("PASS sized smooth compute texture=%ux%u swapchain=%ux%u\n", tw, th, ww, wh);
}

int main(void) {
    int index=0; xcb_connection_t *c=xcb_connect(NULL,&index);
    require(c && !xcb_connection_has_error(c),"XCB connection");
    xcb_screen_iterator_t it=xcb_setup_roots_iterator(xcb_get_setup(c));
    for(int i=0;i<index && it.rem;++i)xcb_screen_next(&it);
    require(it.rem && it.data,"screen");
    run_sized_smooth(c,it.data);
    for (unsigned fused=0;fused<3;++fused) {
        run_rotation(c,it.data,VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR,fused!=0,fused==2);
        run_rotation(c,it.data,VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR,fused!=0,fused==2);
        run_rotation(c,it.data,VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR,fused!=0,fused==2);
        run_rotation(c,it.data,VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR,fused!=0,fused==2);
    }
    run_dense_cache(c,it.data,637,371,512*1024);
    run_dense_cache(c,it.data,3840,2160,16*MIB);
    run(c,it.data,637,371,64*1024);
    run(c,it.data,3840,2160,8*MIB);
    run_lease(c,it.data,637,371,64*1024,8,8);
    run_lease(c,it.data,3840,2160,8*MIB,0,0);
    run_planned(c,it.data,637,371,64*1024,8,8);
    run_planned(c,it.data,3840,2160,8*MIB,0,0);
    for (unsigned mode=0;mode<4;++mode) {
        run_sparse(c,it.data,637,371,64*1024,8,8,mode);
        run_sparse(c,it.data,3840,2160,16*MIB,0,0,mode);
    }
    run_sparse(c,it.data,3840,2160,32*MIB,0,0,3);
    run_sparse(c,it.data,259,133,64*1024,7,11,3);
    xcb_disconnect(c);
    return 0;
}
