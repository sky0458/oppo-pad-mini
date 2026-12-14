/* SPDX-License-Identifier: MIT */
#include "sparse_lease.h"
#include "staging_policy.h"

_Static_assert(sizeof(struct evnc_sparse_lease) <= 1536, "bounded sparse worker metadata");
_Static_assert(EVNC_GPU_MAX_CHUNKS_V4 == EVNC_VK_MAX_BATCH_REGIONS, "matching batch limits");

static bool valid_plan(int64_t kind, const int64_t p[5], uint64_t full, uint64_t base) {
    if (kind < 0 || kind > 2 || p[0] < 0 || p[1] <= 0 || p[1] < p[0]
            || p[2] < 0 || p[3] < 0 || p[3] > EVNC_GPU_MAX_CHUNKS_V4 || p[4] < p[2]
            || (uint64_t)p[4] > full || p[2] % 4 || p[4] % 4) return false;
    if (!kind) return base && (uint64_t)p[0] == base && !p[2] && !p[3] && !p[4];
    if (p[1] <= p[0] || !p[2] || !p[3]) return false;
    return kind == 2 ? !p[0] && p[3] == 1 && (uint64_t)p[2] == full && p[4] == p[2]
        : base && (uint64_t)p[0] == base;
}

int evnc_sparse_plan(struct evnc_sparse_lease *s, const struct evnc_sparse_bridge *b,
        struct evnc_vk_live_wsi *o, uint64_t capture, uint64_t epoch, uint32_t capacity,
        uint32_t x, uint32_t y, uint32_t width, uint32_t height, uint32_t cost, int64_t plan[5]) {
    if (!s || !b || !b->plan || !b->peek || !b->copy || !b->ack || !o || !plan
            || s->phase != EVNC_SPARSE_EMPTY || s->capture || !capture || !epoch
            || !width || !height || (uint64_t)width*height > 16777216u
            || (uint64_t)width*4 > capacity) return -1;
    const bool tiled=evnc_vk_live_is_compute(o);
    if (!evnc_staging_allowed(width, height, tiled,
            (uint64_t)capacity + (tiled ? EVNC_COMPUTE_META_BYTES : 0))) return -1;
    struct evnc_vk_texture_stats texture;
    struct evnc_vk_live_stats live;
    evnc_vk_live_texture_stats(o,&texture);
    evnc_vk_live_stats(o,&live);
    if (texture.transaction || !live.accepting || live.blocked) return -1;
    uint64_t base=texture.valid ? texture.committed_version : 0;
    int64_t values[EVNC_GPU_PLAN_FIELDS_V4];
    int64_t kind=b->plan(capture,epoch,base,x,y,width,height,cost,tiled?1u:0u,
        values,EVNC_GPU_PLAN_FIELDS_V4);
    if (kind < 0) return -1;
    /* Once a Rust plan exists, retain the capture even on validation failure.
     * Never try V1 or another plan on this Lease; caller must retire. */
    *s=(struct evnc_sparse_lease){.capture=capture,.epoch=epoch,.capacity=capacity,
        .phase=EVNC_SPARSE_FAILED};
    if (!valid_plan(kind,values,(uint64_t)width*height*4,base)
            || values[5]<0 || values[5]>UINT32_MAX || values[6]<0 || values[6]>UINT32_MAX
            || values[7]<0 || values[7]>UINT32_MAX
            || values[8]<0 || values[8]>values[2] || values[8]%4
            || ((kind!=0)!=(values[8]!=0))
            || (kind==2 && values[8]!=values[2])) return -1;
    const struct evnc_vk_tile_grid grid={(uint32_t)values[5],(uint32_t)values[6],(uint32_t)values[7]};
    if (!evnc_vk_tile_grid_valid(grid) || (grid.phase&65535u)!=(x&(grid.width-1))
            || (grid.phase>>16)!=(y&(grid.height-1))) return -1;
    if (tiled) s->grid=grid;
    s->source_bytes=(uint32_t)values[8];s->planned_bytes=(uint32_t)values[2];
    s->bounding_bytes=(uint32_t)values[4];s->region_count=(uint32_t)values[3];
    for (uint32_t i=0;i<5;++i) plan[i]=values[i];
    s->base=(uint64_t)plan[0];s->target=(uint64_t)plan[1];s->remaining=(uint64_t)plan[2];
    s->kind=(int32_t)kind;
    s->phase=kind ? EVNC_SPARSE_PLANNED : EVNC_SPARSE_ACK;
    return (int)kind;
}

static int result_or_fail(struct evnc_sparse_lease *s, enum evnc_vk_live_result result) {
    if (result != EVNC_LIVE_OK && result != EVNC_LIVE_BUSY) {
        s->batch.count=0;
        s->phase=EVNC_SPARSE_FAILED;
    }
    return (int)result;
}
int evnc_sparse_begin(struct evnc_sparse_lease *s, struct evnc_vk_live_wsi *o, uint64_t capture) {
    if (!s || !o || !capture || s->capture!=capture || s->phase!=EVNC_SPARSE_PLANNED)
        return EVNC_LIVE_INVALID;
    enum evnc_vk_live_result r=evnc_vk_live_begin_batch(o,s->base,s->target,s->kind==2,s->remaining);
    if (r==EVNC_LIVE_OK) s->phase=EVNC_SPARSE_UPLOADING;
    return result_or_fail(s,r);
}

struct fill_context {
    const struct evnc_sparse_lease *lease;
    const struct evnc_sparse_bridge *bridge;
    uint32_t calls;
};
static int64_t fill(void *context,uint64_t version,uint32_t format,void *dst,size_t bytes) {
    struct fill_context *f=context;
    const struct evnc_sparse_lease *s=f->lease;
    if (++f->calls!=1 || version!=s->target ||
            (format!=VK_FORMAT_B8G8R8A8_UNORM && format!=VK_FORMAT_R8G8B8A8_UNORM)) return -1;
    if (s->grid.width && format!=VK_FORMAT_B8G8R8A8_UNORM) return -1;
    const uint32_t encoding=s->grid.width ? 2u : (format==VK_FORMAT_B8G8R8A8_UNORM ? 0u : 1u);
    return f->bridge->copy(s->capture,s->epoch,version,s->capacity,s->batch.chunks,s->batch.count,
        dst,bytes,encoding);
}
static bool prepare_batch(struct evnc_sparse_lease *s, const struct evnc_sparse_bridge *b) {
    struct evnc_sparse_batch_cache *cache=&s->batch;
    if (cache->count) return true;
    uint32_t meta[2]={0};
    int64_t count=b->peek(s->capture,s->epoch,s->target,s->capacity,cache->chunks,EVNC_GPU_MAX_CHUNKS_V4,meta,2);
    if (count<=0 || count>EVNC_GPU_MAX_CHUNKS_V4 || !meta[0] || meta[0]>s->capacity
            || meta[0]>s->remaining || meta[1]>1 || (meta[1]!=0)!=(meta[0]==s->remaining)) return false;
    for (uint32_t i=0;i<(uint32_t)count;++i) {
        const struct evnc_gpu_chunk_v4 *p=&cache->chunks[i];
        cache->regions[i]=(struct evnc_vk_batch_region){p->x,p->y,p->width,p->height,p->offset};
    }
    cache->bytes=meta[0];cache->final=meta[1]!=0;
    cache->count=(uint32_t)count;
    return true;
}
static struct evnc_vk_upload_batch batch_for(const struct evnc_sparse_lease *s) {
    return (struct evnc_vk_upload_batch){.regions=s->batch.regions,.count=s->batch.count,
        .bytes=s->batch.bytes,.grid=s->grid};
}
int evnc_sparse_stage(struct evnc_sparse_lease *s, const struct evnc_sparse_bridge *b,
        struct evnc_vk_live_wsi *o, uint64_t capture) {
    if (!s || !b || !b->peek || !b->copy || !o || !capture || s->capture!=capture || !s->remaining)
        return EVNC_LIVE_INVALID;
    if (s->phase==EVNC_SPARSE_READY_TO_SUBMIT) return EVNC_SPARSE_STAGED;
    if (s->phase!=EVNC_SPARSE_UPLOADING) return EVNC_LIVE_INVALID;
    if (!prepare_batch(s,b)) return result_or_fail(s,EVNC_LIVE_INVALID);
    struct fill_context f={.lease=s,.bridge=b};
    const struct evnc_vk_upload_batch batch=batch_for(s);
    const bool final=s->batch.final;
    enum evnc_vk_live_result r=final ? evnc_vk_live_prepare_final_batch(o,&batch,fill,&f)
        : evnc_vk_live_upload_batch_fill(o,&batch,fill,&f);
    if ((r==EVNC_LIVE_OK && f.calls!=1) || (r==EVNC_LIVE_BUSY && f.calls)) {
        evnc_vk_live_retire(o);return result_or_fail(s,EVNC_LIVE_INVALID);
    }
    if (r!=EVNC_LIVE_OK) return result_or_fail(s,r);
    if (final) {
        s->phase=EVNC_SPARSE_READY_TO_SUBMIT;
        return EVNC_SPARSE_STAGED;
    }
    s->remaining-=batch.bytes;
    s->batch.count=0;
    return EVNC_LIVE_OK;
}
int evnc_sparse_submit(struct evnc_sparse_lease *s, struct evnc_vk_live_wsi *o, uint64_t capture) {
    if (!s || !o || !capture || s->capture!=capture || s->phase!=EVNC_SPARSE_READY_TO_SUBMIT ||
            !s->batch.count || !s->batch.final || s->remaining!=s->batch.bytes)
        return EVNC_LIVE_INVALID;
    const struct evnc_vk_upload_batch batch=batch_for(s);
    enum evnc_vk_live_result r=evnc_vk_live_submit_final_batch(o,&batch);
    if (r!=EVNC_LIVE_OK) return result_or_fail(s,r);
    s->remaining=0;
    s->batch.count=0;
    s->phase=EVNC_SPARSE_ACK;
    return EVNC_SPARSE_FINAL;
}
int evnc_sparse_advance(struct evnc_sparse_lease *s, const struct evnc_sparse_bridge *b,
        struct evnc_vk_live_wsi *o, uint64_t capture) {
    const int stage=evnc_sparse_stage(s,b,o,capture);
    return stage==EVNC_SPARSE_STAGED ? evnc_sparse_submit(s,o,capture) : stage;
}
bool evnc_sparse_ack(struct evnc_sparse_lease *s, const struct evnc_sparse_bridge *b,
        struct evnc_vk_live_wsi *o, uint64_t capture) {
    if (!s || !b || !b->ack || !o || !capture || s->capture!=capture
            || s->phase!=EVNC_SPARSE_ACK || s->remaining || s->batch.count) return false;
    struct evnc_vk_texture_stats texture;
    struct evnc_vk_live_stats live;
    evnc_vk_live_texture_stats(o,&texture);evnc_vk_live_stats(o,&live);
    const uint64_t expected=s->kind ? s->target : s->base;
    if (!texture.valid || texture.transaction || live.blocked || !live.accepting
            || texture.committed_version!=expected || texture.submitted_version!=expected
            || b->ack(capture,s->epoch,texture.committed_version,texture.submitted_version)!=0) {
        s->phase=EVNC_SPARSE_FAILED;return false;
    }
    *s=(struct evnc_sparse_lease){0};
    return true;
}
