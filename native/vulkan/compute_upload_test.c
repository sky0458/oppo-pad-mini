/* SPDX-License-Identifier: MIT */
#include "compute_upload.h"
#include "probe_internal.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

extern void *evnc_test_compute_budget_new(uint32_t,uint32_t);
extern int32_t evnc_test_budget_reserve(void *,uint64_t,uint64_t);
extern void evnc_test_budget_release(void *);
extern int32_t evnc_test_budget_finish(void *,uint32_t);

static void require(bool condition,const char *message) {
    if (!condition) { fprintf(stderr,"FAIL compute: %s\n",message); exit(1); }
}
#define OK(call) require((call)==VK_SUCCESS,#call)
struct test {
    struct evnc_vk_resources *r;
    struct evnc_compute_upload upload;
    VkDeviceMemory image_mem, staging_mem;
    VkCommandPool pool;
    VkCommandBuffer read;
    VkFence fence;
    unsigned char *mapped;
    bool seeded;
    PFN_vkQueueSubmit submit;
    PFN_vkWaitForFences wait;
    PFN_vkResetFences reset;
    PFN_vkFlushMappedMemoryRanges flush;
    PFN_vkInvalidateMappedMemoryRanges invalidate;
    PFN_vkBeginCommandBuffer begin;
    PFN_vkEndCommandBuffer end;
    PFN_vkResetCommandPool reset_pool;
    PFN_vkCmdPipelineBarrier barrier;
    PFN_vkCmdCopyImageToBuffer copy;
};
static void execute(struct test *t,VkCommandBuffer cmd) {
    OK(t->reset(t->r->device,1,&t->fence));
    const VkSubmitInfo info={.sType=VK_STRUCTURE_TYPE_SUBMIT_INFO,.commandBufferCount=1,.pCommandBuffers=&cmd};
    OK(t->submit(t->r->queue,1,&info,t->fence));
    OK(t->wait(t->r->device,1,&t->fence,VK_TRUE,10000000000ull));
}
static void pixel(unsigned char *p,uint32_t x,uint32_t y,uint32_t v) {
    p[0]=(unsigned char)(x*17+y*3+v*51);p[1]=(unsigned char)(y*13+x+v*37);
    p[2]=(unsigned char)(x^y^v*19);p[3]=(unsigned char)(x+y+v*11);
}
/* Independent host reference: enumerate clipped storage blocks, then their
 * contiguous rows. Never use the shader's inverse pixel-index formula. */
static void pack_tiled(unsigned char *start,const struct evnc_vk_batch_region *r,
        uint32_t tw,uint32_t th,uint32_t px,uint32_t py,uint32_t v) {
    unsigned char *dst=start;
    for(uint32_t y=0;y<r->height;) {
        uint32_t rows=th-((py+r->y+y)&(th-1));
        if(rows>r->height-y) rows=r->height-y;
        for(uint32_t x=0;x<r->width;) {
            uint32_t cols=tw-((px+r->x+x)&(tw-1));
            if(cols>r->width-x) cols=r->width-x;
            for(uint32_t dy=0;dy<rows;++dy) for(uint32_t dx=0;dx<cols;++dx) {
                unsigned char rgba[4];pixel(rgba,r->x+x+dx,r->y+y+dy,v);
                dst[0]=rgba[2];dst[1]=rgba[1];dst[2]=rgba[0];dst[3]=rgba[3];
                dst+=4;
            }
            x+=cols;
        }
        y+=rows;
    }
    require(dst==start+(size_t)r->width*r->height*4,"tiled payload exact");
}
static void upload(struct test *t,const struct evnc_vk_upload_batch *b,uint32_t v) {
    struct evnc_compute_meta meta;
    const uint32_t widths[]={64,32,128,8},heights[]={32,32,16,8};
    const uint32_t tw=widths[v%4],th=heights[v%4];
    const uint32_t px=(v==0&&t->r->width==3840)?0:(7+v*3)&(tw-1);
    const uint32_t py=(v==0&&t->r->width==3840)?0:(11+v*5)&(th-1);
    struct evnc_vk_upload_batch batch=*b;
    batch.grid=(struct evnc_vk_tile_grid){tw,th,px|(py<<16)};
    require(evnc_compute_meta_build(t->r->width,t->r->height,t->r->staging_capacity,&batch,&meta),"metadata");
    for(uint32_t i=0;i<b->count;++i)
        pack_tiled(t->mapped+b->regions[i].offset,&b->regions[i],tw,th,px,py,v);
    memcpy(t->mapped+t->r->staging_capacity-EVNC_COMPUTE_META_BYTES,&meta,sizeof(meta));
    VkMappedMemoryRange ranges[2];
    uint32_t count=evnc_compute_flush_ranges(t->r->staging_capacity,t->r->report->staging_bytes,
        b->bytes,t->r->report->non_coherent_atom_size,t->staging_mem,ranges);
    require(count>0,"valid exact mapped flush ranges");
    OK(t->flush(t->r->device,count,ranges));
    execute(t,t->upload.commands[t->seeded?1:0]);t->seeded=true;
}
static void verify(struct test *t,const struct evnc_vk_batch_region *changed,uint32_t count,uint32_t version) {
    const uint32_t w=t->r->width,h=t->r->height;
    uint32_t rows=(uint32_t)(t->r->staging_capacity/(w*4ull));
    require(rows>0,"readback rows");
    for(uint32_t y=0;y<h;) {
        uint32_t n=h-y<rows?h-y:rows;
        OK(t->reset_pool(t->r->device,t->pool,0));
        const VkCommandBufferBeginInfo begin={.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,.flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
        OK(t->begin(t->read,&begin));
        VkBufferMemoryBarrier b={.sType=VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
            .srcAccessMask=VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_INDIRECT_COMMAND_READ_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,
            .dstAccessMask=VK_ACCESS_TRANSFER_WRITE_BIT,.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED,.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED,
            .buffer=*t->r->staging,.size=VK_WHOLE_SIZE};
        t->barrier(t->read,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,0,0,NULL,1,&b,0,NULL);
        const VkBufferImageCopy copy={.imageSubresource={VK_IMAGE_ASPECT_COLOR_BIT,0,0,1},
            .imageOffset={0,(int32_t)y,0},.imageExtent={w,n,1}};
        t->copy(t->read,*t->r->image,VK_IMAGE_LAYOUT_GENERAL,*t->r->staging,1,&copy);
        b.srcAccessMask=VK_ACCESS_TRANSFER_WRITE_BIT;b.dstAccessMask=VK_ACCESS_HOST_READ_BIT;
        t->barrier(t->read,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,0,NULL,1,&b,0,NULL);
        OK(t->end(t->read));execute(t,t->read);
        const VkMappedMemoryRange range={.sType=VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,.memory=t->staging_mem,.size=VK_WHOLE_SIZE};
        OK(t->invalidate(t->r->device,1,&range));
        for(uint32_t j=0;j<n;++j) for(uint32_t x=0;x<w;++x) {
            uint32_t v=0;
            for(uint32_t k=0;k<count;++k) {
                const struct evnc_vk_batch_region *q=&changed[k];
                if(x>=q->x&&x-q->x<q->width&&y+j>=q->y&&y+j-q->y<q->height) v=version;
            }
            unsigned char p[4];pixel(p,x,y+j,v);
            require(!memcmp(t->mapped+((size_t)j*w+x)*4,p,4),"exact RGBA pixel");
        }
        y+=n;
    }
}
static enum evnc_vk_status oracle(struct evnc_vk_resources *r,void *budget,VkResult *result) {
    const struct evnc_vk_report *req=r->report;
    if(evnc_test_budget_reserve(budget,req->image_bytes,req->staging_bytes)) return EVNC_VK_BUDGET_REJECTED;
    struct test t={.r=r};
#define LOAD(type,name) PFN_##type name=(PFN_##type)r->get_device(r->device,#type);require(name!=NULL,#type)
#define FIELD(type,name) t.name=(PFN_##type)r->get_device(r->device,#type);require(t.name!=NULL,#type)
    LOAD(vkAllocateMemory,allocate);LOAD(vkFreeMemory,free_mem);
    LOAD(vkBindImageMemory,bind_image);LOAD(vkBindBufferMemory,bind_buffer);
    LOAD(vkMapMemory,map);LOAD(vkUnmapMemory,unmap);
    LOAD(vkCreateCommandPool,create_pool);LOAD(vkDestroyCommandPool,destroy_pool);
    LOAD(vkAllocateCommandBuffers,alloc_cmd);LOAD(vkCreateFence,create_fence);LOAD(vkDestroyFence,destroy_fence);
    LOAD(vkDestroyImage,destroy_image);LOAD(vkDestroyBuffer,destroy_buffer);
    FIELD(vkQueueSubmit,submit);FIELD(vkWaitForFences,wait);FIELD(vkResetFences,reset);
    FIELD(vkFlushMappedMemoryRanges,flush);FIELD(vkInvalidateMappedMemoryRanges,invalidate);
    FIELD(vkBeginCommandBuffer,begin);FIELD(vkEndCommandBuffer,end);FIELD(vkResetCommandPool,reset_pool);
    FIELD(vkCmdPipelineBarrier,barrier);FIELD(vkCmdCopyImageToBuffer,copy);
#undef LOAD
#undef FIELD
    const VkMemoryDedicatedAllocateInfo id={.sType=VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,.image=*r->image};
    const VkMemoryDedicatedAllocateInfo sd={.sType=VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,.buffer=*r->staging};
    VkMemoryAllocateInfo a={.sType=VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,.pNext=&id,.allocationSize=req->image_bytes,.memoryTypeIndex=req->image_memory_type};
    OK(allocate(r->device,&a,NULL,&t.image_mem));OK(bind_image(r->device,*r->image,t.image_mem,0));
    a.pNext=&sd;a.allocationSize=req->staging_bytes;a.memoryTypeIndex=req->staging_memory_type;
    OK(allocate(r->device,&a,NULL,&t.staging_mem));OK(bind_buffer(r->device,*r->staging,t.staging_mem,0));
    void *mapped=NULL;OK(map(r->device,t.staging_mem,0,VK_WHOLE_SIZE,0,&mapped));t.mapped=mapped;
    require(evnc_compute_upload_create(&t.upload,r->device,req->queue_family,r->get_device,*r->image,*r->staging,r->staging_capacity,result)==EVNC_VK_OK,"create fixed commands");
    const VkCommandPoolCreateInfo pool={.sType=VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,.queueFamilyIndex=req->queue_family};
    OK(create_pool(r->device,&pool,NULL,&t.pool));
    const VkCommandBufferAllocateInfo cmd={.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,.commandPool=t.pool,.level=VK_COMMAND_BUFFER_LEVEL_PRIMARY,.commandBufferCount=1};
    OK(alloc_cmd(r->device,&cmd,&t.read));
    const VkFenceCreateInfo fence={.sType=VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};OK(create_fence(r->device,&fence,NULL,&t.fence));
    uint32_t rows=(uint32_t)((r->staging_capacity-EVNC_COMPUTE_META_BYTES)/(r->width*4ull));
    require(rows>0,"seed rows");
    for(uint32_t y=0;y<r->height;) {
        const uint32_t n=r->height-y<rows?r->height-y:rows;
        const struct evnc_vk_batch_region q={0,y,r->width,n,0};
        const struct evnc_vk_upload_batch b={.regions=&q,.count=1,.bytes=r->width*n*4};
        upload(&t,&b,0);y+=n;
    }
    verify(&t,NULL,0,0);
    if(r->width>=128&&r->height>=128) {
        struct evnc_vk_batch_region q[32];uint32_t bytes=0;
        for(uint32_t i=0;i<32;++i) {
            uint32_t k=31-i;
            q[i]=(struct evnc_vk_batch_region){(k%8)*16,(k/8)*16,1+k%11,1+k%13,bytes};
            bytes+=q[i].width*q[i].height*4;
        }
        struct evnc_vk_upload_batch b={.regions=q,.count=32,.bytes=bytes};
        upload(&t,&b,1);verify(&t,q,32,1);
        for(uint32_t i=0;i<16;++i){struct evnc_vk_batch_region z=q[i];q[i]=q[31-i];q[31-i]=z;}
        bytes=0;for(uint32_t i=0;i<32;++i){q[i].offset=bytes;bytes+=q[i].width*q[i].height*4;}
        upload(&t,&b,0);verify(&t,NULL,0,0);
        q[0]=(struct evnc_vk_batch_region){3,5,9,9,0};
        b.count=1;b.bytes=9*9*4;upload(&t,&b,2);verify(&t,q,1,2);
        upload(&t,&b,0);verify(&t,NULL,0,0);
        q[0]=(struct evnc_vk_batch_region){r->width-1,r->height-17,1,17,0};
        b.bytes=17*4;upload(&t,&b,3);verify(&t,q,1,3);
        upload(&t,&b,0);verify(&t,NULL,0,0);
        q[0]=(struct evnc_vk_batch_region){0,r->height-1,r->width,1,0};
        b.bytes=r->width*4;upload(&t,&b,2);verify(&t,q,1,2);
    }
    destroy_fence(r->device,t.fence,NULL);destroy_pool(r->device,t.pool,NULL);
    evnc_compute_upload_destroy(&t.upload);unmap(r->device,t.staging_mem);
    destroy_buffer(r->device,*r->staging,NULL);*r->staging=VK_NULL_HANDLE;
    destroy_image(r->device,*r->image,NULL);*r->image=VK_NULL_HANDLE;
    free_mem(r->device,t.staging_mem,NULL);free_mem(r->device,t.image_mem,NULL);evnc_test_budget_release(budget);
    return EVNC_VK_OK;
}
static void run(uint32_t w,uint32_t h,uint64_t bytes,bool admit) {
    struct evnc_vk_report report={0};void *budget=evnc_test_compute_budget_new(admit,bytes==EVNC_UHD_STAGING_BYTES);require(budget!=NULL,"budget");
    enum evnc_vk_status status=evnc_vk_with_compute_resources(w,h,bytes,&report,oracle,budget);
    require(status==(admit?EVNC_VK_OK:EVNC_VK_BUDGET_REJECTED),"compute oracle status");
    require(evnc_test_budget_finish(budget,admit)==0,"budget release");
    printf("PASS compute %ux%u staging=%llu admitted=%u\n",w,h,(unsigned long long)bytes,(unsigned)admit);
}
static void flush_range_tests(void) {
    VkMappedMemoryRange ranges[2];
    VkDeviceMemory mem=(VkDeviceMemory)(uintptr_t)1;
    require(evnc_compute_flush_ranges(16384,16384,64,256,mem,ranges)==2
        && ranges[0].offset==0 && ranges[0].size==256
        && ranges[1].offset==15360 && ranges[1].size==VK_WHOLE_SIZE,"sparse disjoint atom ranges");
    require(evnc_compute_flush_ranges(16384,16384,15360,4096,mem,ranges)==1
        && ranges[0].size==VK_WHOLE_SIZE,"dense ranges merge");
    require(evnc_compute_flush_ranges(16000,16500,100,256,mem,ranges)==2
        && ranges[0].size==256 && ranges[1].offset==14848 && ranges[1].size==1280,"padded allocation");
    require(evnc_compute_flush_ranges(16384,16384,15361,256,mem,ranges)==0,"reject metadata overlap");
    require(evnc_compute_flush_ranges(16384,16384,64,0,mem,ranges)==0,"reject zero atom");
    require(evnc_compute_flush_ranges(16384,16000,64,256,mem,ranges)==0,"reject truncated allocation");
}
int main(void) {
    flush_range_tests();
    struct evnc_compute_meta m;
    struct evnc_vk_batch_region q[]={{0,0,9,9,0},{20,20,1,17,324}};
    struct evnc_vk_upload_batch b={.regions=q,.count=2,.bytes=392,.grid={64,32,7u|(11u<<16)}};
    require(evnc_compute_meta_build(100,100,2048,&b,&m)&&m.total_groups==7&&m.regions[1].pixel_word==81
        && m.grid.width==64 && m.grid.height==32 && m.grid.phase==(7u|(11u<<16)),"prefix and exact grid");
    const struct evnc_vk_tile_grid grid=b.grid;
    b.grid=(struct evnc_vk_tile_grid){0};
    require(!evnc_compute_meta_build(100,100,2048,&b,&m),"missing grid");
    b.grid=(struct evnc_vk_tile_grid){63,32,0};
    require(!evnc_compute_meta_build(100,100,2048,&b,&m),"non-power-of-two grid");
    b.grid=(struct evnc_vk_tile_grid){64,32,64};
    require(!evnc_compute_meta_build(100,100,2048,&b,&m),"out-of-grid horizontal phase");
    b.grid=(struct evnc_vk_tile_grid){64,32,32u<<16};
    require(!evnc_compute_meta_build(100,100,2048,&b,&m),"out-of-grid vertical phase");
    b.grid=grid;
    q[1].offset=320;require(!evnc_compute_meta_build(100,100,2048,&b,&m),"bad offset");
    q[1].offset=324;q[1].x=0;q[1].y=0;require(!evnc_compute_meta_build(100,100,2048,&b,&m),"overlap");
    q[1].x=100;require(!evnc_compute_meta_build(100,100,2048,&b,&m),"bounds");
    q[1].x=20;q[1].y=20;b.bytes=396;require(!evnc_compute_meta_build(100,100,2048,&b,&m),"byte mismatch");
    require(!evnc_staging_allowed(3840,2160,false,EVNC_UHD_STAGING_BYTES),"Transfer stays bounded");
    require(!evnc_staging_allowed(3841,2160,true,EVNC_UHD_STAGING_BYTES),"wrong geometry");
    require(!evnc_staging_allowed(3840,2160,true,EVNC_UHD_STAGING_BYTES-4),"wrong allocation size");
    require(evnc_staging_allowed(2160,3840,true,EVNC_UHD_STAGING_BYTES),"rotated UHD");
    run(3840,2160,EVNC_UHD_STAGING_BYTES,true);
    run(2160,3840,EVNC_UHD_STAGING_BYTES,true);
    run(3840,2160,EVNC_UHD_STAGING_BYTES,false);
    run(1,1,65536,true);run(637,371,65536,true);run(3840,2160,16ull*1024*1024,true);run(637,371,65536,false);
    puts("PASS immutable tile-packed compute: exact pixels, clipped phases, sparse reorder, seed, and budget");
    return 0;
}
