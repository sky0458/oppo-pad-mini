/* SPDX-License-Identifier: MIT
 * Android worker-only Vulkan ABI. Integer generation handles, never pointers.
 * A blocked owner retains the platform/window/budget until process teardown;
 * it must never be replaced or destroyed on an unproven timeout.
 */
#define _POSIX_C_SOURCE 200809L
#include <time.h>
#include <jni.h>
#include <android/native_window_jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdbool.h>
#include <dlfcn.h>
#include "gpu_lease_bridge.h"
#include "../vulkan/live_wsi.h"
#include "../vulkan/unified_arena.h"
#include "../vulkan/compute_upload.h"
#include "../vulkan/sparse_lease.h"

extern enum evnc_vk_status evnc_vk_live_android_open_direct(ANativeWindow *, uint32_t, uint32_t,
    struct evnc_uvpp_arena *, struct evnc_vk_live_wsi **, int32_t *);
extern void *evnc_gpu_budget_new(uint32_t uhd_compute);
extern int32_t evnc_gpu_budget_reserve(void *, uint64_t, uint64_t);
extern void evnc_gpu_budget_release(void *);
extern int32_t evnc_gpu_budget_dispose(void *);
extern enum evnc_vk_status evnc_vk_live_android_open_texture(ANativeWindow *, uint32_t, uint32_t, uint64_t, bool,
    const struct evnc_vk_memory_owner *, struct evnc_vk_live_wsi **, int32_t *);

#define JNI_NAME(name) Java_io_github_externalvnc_controller_VulkanSurfaceSession_##name
#define UNUSED (void)env; (void)type
#define INVALID EVNC_LIVE_INVALID
static pthread_mutex_t gate = PTHREAD_MUTEX_INITIALIZER;
static struct evnc_vk_live_wsi *owner;
static void *budget;
static struct evnc_uvpp_arena *arena;
static const void *flight_pin;
static bool direct_submitted;
static uint64_t direct_publish_ns, direct_draw_ns;
static uint64_t monotonic_ns(void) {
    struct timespec now;
    return clock_gettime(CLOCK_MONOTONIC, &now) ? 0 :
        (uint64_t)now.tv_sec * 1000000000u + (uint64_t)now.tv_nsec;
}
typedef int64_t (*snapshot_fn)(uint64_t,uint64_t,void *,const void **);
typedef void (*unpin_fn)(const void *);
static snapshot_fn snapshot;
static unpin_fn unpin;
static pthread_t worker;
static uint64_t generation;
static bool stranded;
static void *core_library;
static evnc_gpu_lease_plan_v1_fn plan_direct;
static evnc_gpu_lease_ack_v1_fn ack_direct;
static uint32_t output_width, output_height;
struct planned_lease {
    uint64_t capture, target;
    uint32_t crop_x, crop_y;
    int32_t kind;
    bool rendered;
};
static struct planned_lease planned;
static struct evnc_sparse_lease sparse;
static struct evnc_sparse_bridge sparse_bridge;
static uint32_t sparse_capacity;

static bool enter(jlong id) {
    if (pthread_mutex_trylock(&gate) != 0) return false;
    if (!owner || id <= 0 || (uint64_t)id != generation || !pthread_equal(worker, pthread_self())) {
        pthread_mutex_unlock(&gate);
        return false;
    }
    return true;
}
static jint leave(enum evnc_vk_live_result result) {
    pthread_mutex_unlock(&gate);
    return (jint)result;
}

/* Resolve only the versioned bridge, not hidden Rust symbols. Retain the
 * library reference while this process can use the callback. */
static bool load_core(void) {
    if (!core_library) core_library = dlopen("libexternal_vnc_core.so", RTLD_NOW | RTLD_LOCAL);
    return core_library != NULL;
}
static bool resolve_sparse(void) {
    if (sparse_bridge.plan) return true;
    if (!load_core()) return false;
    struct evnc_sparse_bridge candidate={
        (evnc_gpu_lease_plan_v4_fn)dlsym(core_library,"evnc_gpu_lease_plan_v4"),
        (evnc_gpu_lease_peek_v4_fn)dlsym(core_library,"evnc_gpu_lease_peek_v4"),
        (evnc_gpu_lease_copy_v4_fn)dlsym(core_library,"evnc_gpu_lease_copy_v4"),
        (evnc_gpu_lease_ack_v4_fn)dlsym(core_library,"evnc_gpu_lease_ack_v4")};
    if (!candidate.plan || !candidate.peek || !candidate.copy || !candidate.ack) return false;
    sparse_bridge=candidate;
    return true;
}
static bool resolve_direct(void) {
    if (!load_core()) return false;
    snapshot = (snapshot_fn)dlsym(core_library, "evnc_gpu_lease_snapshot_v1");
    unpin = (unpin_fn)dlsym(core_library, "evnc_gpu_lease_unpin_v1");
    plan_direct = (evnc_gpu_lease_plan_v1_fn)dlsym(core_library, "evnc_gpu_lease_plan_direct_v1");
    ack_direct = (evnc_gpu_lease_ack_v1_fn)dlsym(core_library, "evnc_gpu_lease_ack_v1");
    return snapshot && unpin && plan_direct && ack_direct;
}
JNIEXPORT jint JNICALL JNI_NAME(nativeVersion)(JNIEnv *env, jclass type) {
    UNUSED;
    return 19;
}
/* -200-status certifies rollback of this open, including WSI occupancy and
 * budget tickets. -100-status is ambiguous and must retain Java admission. */
JNIEXPORT jlong JNICALL JNI_NAME(nativeOpen)(JNIEnv *env, jclass type, jobject surface,
        jint width, jint height, jint window_width, jint window_height, jlong staging,
        jboolean direct, jlong transport, jlong geometry) {
    (void)type;
    if (!surface || width <= 0 || height <= 0 || transport <= 0 || geometry <= 0
            || window_width <= 0 || window_height <= 0 || window_width > width || window_height > height
            || (uint64_t)width * height > 16777216ull) return -101;
    if (pthread_mutex_trylock(&gate) != 0) return -110;
    jlong answer = -110;
    if (owner || stranded || !evnc_vk_live_unoccupied() || generation >= (uint64_t)INT64_MAX) goto done;
    /* The mapped route does not allocate, copy or bind a staging buffer.
     * Its ABI admission is independent of the fallback upload bridge. */
    arena = direct ? evnc_uvpp_acquire() : NULL;
    if (!load_core() || (direct ? !resolve_direct() : !resolve_sparse())) {
        answer = -200 - EVNC_VK_MISSING_ENTRY;
        goto done;
    }
    typedef int32_t (*scope_fn)(uint64_t,uint64_t,const void *);
    scope_fn matches = (scope_fn)dlsym(core_library, "evnc_gpu_arena_matches_v1");
    if (!matches) {answer = -200 - EVNC_VK_MISSING_ENTRY; goto done;}
    if ((direct && !arena) || !matches((uint64_t)transport, (uint64_t)geometry, arena)) {
        answer = -200 - EVNC_VK_SURFACE_CHANGED;
        goto done;
    }
    if (!arena && (staging <= 0 || !evnc_staging_allowed(width, height, true, (uint64_t)staging))) {
        answer = -101;
        goto done;
    }
    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!window) {answer = -201; goto done;}
    if (ANativeWindow_getWidth(window) != window_width || ANativeWindow_getHeight(window) != window_height) {
        ANativeWindow_release(window);
        answer = -201;
        goto done;
    }
    int32_t vk_result = 0;
    enum evnc_vk_status status;
    if (arena) {
        status = evnc_vk_live_android_open_direct(window,
            (uint32_t)width, (uint32_t)height, arena, &owner, &vk_result);
    } else {
        budget = evnc_gpu_budget_new(staging == EVNC_UHD_STAGING_BYTES);
        if (!budget) {ANativeWindow_release(window); answer = -208; goto done;}
        const struct evnc_vk_memory_owner admission = {budget, evnc_gpu_budget_reserve, evnc_gpu_budget_release};
        status = evnc_vk_live_android_open_texture(window, (uint32_t)width, (uint32_t)height,
            (uint64_t)staging, true, &admission, &owner, &vk_result);
    }
    ANativeWindow_release(window);
    if (status != EVNC_VK_OK) {
        if (arena) {evnc_uvpp_release(arena); arena = NULL;}
        else if (evnc_gpu_budget_dispose(budget) == 0) budget = NULL;
        else stranded = true;
        if (!budget && !owner && evnc_vk_live_unoccupied() && !stranded) {
            answer = -200 - (jlong)status;
        } else {
            stranded = true;
            answer = -100 - (jlong)status;
        }
        goto done;
    }
    direct_submitted = false;
    worker = pthread_self();
    output_width = (uint32_t)width; output_height = (uint32_t)height;
    planned = (struct planned_lease){0};
    sparse = (struct evnc_sparse_lease){0};
    sparse_capacity = arena ? 0 : (uint32_t)staging - EVNC_COMPUTE_META_BYTES;
    answer = (jlong)++generation;
done:
    if (arena && !owner) {evnc_uvpp_release(arena); arena = NULL;}
    pthread_mutex_unlock(&gate);
    return answer;
}
static bool valid_planned_bounds(int64_t kind, const int64_t plan[6], jint width, jint height) {
    if (kind == 0) return plan[2] == 0 && plan[3] == 0 && plan[4] == 0 && plan[5] == 0;
    if (kind != 1 && kind != 2) return false;
    if (plan[0] < 0 || plan[1] <= plan[0] || plan[2] < 0 || plan[3] < 0
            || plan[4] <= plan[2] || plan[5] <= plan[3] || plan[4] > width || plan[5] > height)
        return false;
    return kind == 1 ? plan[0] > 0 : plan[0] == 0 && plan[2] == 0 && plan[3] == 0
        && plan[4] == width && plan[5] == height;
}
JNIEXPORT jint JNICALL JNI_NAME(nativePlanDirect)(JNIEnv *env, jclass type, jlong id, jlong capture,
        jint x, jint y, jint width, jint height, jlongArray destination) {
    (void)type;
    if (capture <= 0 || x < 0 || y < 0 || width <= 0 || height <= 0
            || !destination || (*env)->GetArrayLength(env, destination) != 6 || !enter(id)) return -1;
    jint answer = -1;
    struct evnc_vk_texture_stats stats;
    evnc_vk_live_texture_stats(owner, &stats);
    struct evnc_vk_live_stats live;
    evnc_vk_live_stats(owner, &live);
    if (arena && !planned.capture && plan_direct && !stats.transaction && live.accepting && !live.blocked
            && (uint32_t)width == output_width && (uint32_t)height == output_height) {
        int64_t plan[6];
        int64_t result = plan_direct((uint64_t)capture, generation, stats.valid ? stats.committed_version : 0,
            (uint32_t)x, (uint32_t)y, (uint32_t)width, (uint32_t)height, plan);
        if (valid_planned_bounds(result, plan, width, height)) {
            planned = (struct planned_lease){.capture = (uint64_t)capture,
                .target = (uint64_t)plan[1], .crop_x = (uint32_t)x, .crop_y = (uint32_t)y, .kind = (int32_t)result};
            jlong values[6];
            for (size_t i = 0; i < 6; ++i) values[i] = (jlong)plan[i];
            (*env)->SetLongArrayRegion(env, destination, 0, 6, values);
            if (!(*env)->ExceptionCheck(env)) answer = (jint)result;
        }
    }
    pthread_mutex_unlock(&gate);
    return answer;
}
/* Sparse V4 worker calls for the lifetime of an admitted owner.
 * Only five metadata longs cross JNI; descriptors stay on worker stack. */
JNIEXPORT jint JNICALL JNI_NAME(nativePlanSparse)(JNIEnv *env,jclass type,jlong id,jlong capture,
        jint x,jint y,jint width,jint height,jlongArray destination) {
    (void)type;
    if (capture<=0 || x<0 || y<0 || width<=0 || height<=0 || !destination
            || (*env)->GetArrayLength(env,destination)!=5 || !enter(id)) return -1;
    jint answer=-1;
    if (!arena && !planned.capture && !sparse.capture && resolve_sparse() &&
            (uint32_t)width==output_width && (uint32_t)height==output_height) {
        int64_t values[5];
        // Conservative initial coefficient: merge only without extra bytes.
        int kind=evnc_sparse_plan(&sparse,&sparse_bridge,owner,(uint64_t)capture,generation,
            sparse_capacity,(uint32_t)x,(uint32_t)y,(uint32_t)width,(uint32_t)height,0,values);
        if (kind>=0) {
            jlong out[5];
            for (size_t i=0;i<5;++i) out[i]=(jlong)values[i];
            (*env)->SetLongArrayRegion(env,destination,0,5,out);
            if (!(*env)->ExceptionCheck(env)) answer=(jint)kind;
        }
    }
    pthread_mutex_unlock(&gate);return answer;
}
/* ABI 16. A pending queue fence takes precedence over a simultaneous WSI
 * wait. BEGIN precedes all uploads, so its queue wait belongs to the prior
 * flight. Once BEGIN succeeds, only a standalone batch can own that fence. */
#define SPARSE_QUEUE_BUSY 6
static jint sparse_worker_result(int status) {
    if (status == EVNC_LIVE_BUSY && evnc_vk_live_submission_pending(owner))
        return SPARSE_QUEUE_BUSY;
    return (jint)status;
}
JNIEXPORT jint JNICALL JNI_NAME(nativeBeginSparse)(JNIEnv *env,jclass type,jlong id,jlong capture) {
    UNUSED;
    if (capture<=0 || !enter(id)) return INVALID;
    jint r=sparse_worker_result(evnc_sparse_begin(&sparse,owner,(uint64_t)capture));
    pthread_mutex_unlock(&gate);return (jint)r;
}
JNIEXPORT jint JNICALL JNI_NAME(nativeAdvanceSparse)(JNIEnv *env,jclass type,jlong id,jlong capture) {
    UNUSED;
    if (capture<=0 || !enter(id)) return INVALID;
    jint r=sparse_worker_result(evnc_sparse_stage(&sparse,&sparse_bridge,owner,(uint64_t)capture));
    pthread_mutex_unlock(&gate);return (jint)r;
}
JNIEXPORT jint JNICALL JNI_NAME(nativeFinishSparse)(JNIEnv *env,jclass type,jlong id,jlong capture) {
    UNUSED;
    if (capture<=0 || !enter(id)) return INVALID;
    jint r=sparse_worker_result(evnc_sparse_submit(&sparse,owner,(uint64_t)capture));
    pthread_mutex_unlock(&gate);return r;
}
/* ABI v7: append bounded native upload attribution to the existing ACK.
 * Never add a second JNI crossing or borrow a pixel buffer for diagnostics. */
JNIEXPORT jboolean JNICALL JNI_NAME(nativeAckLease)(JNIEnv *env, jclass type, jlong id, jlong capture,
        jlongArray timing) {
    (void)type;
    if (capture <= 0 || (timing && (*env)->GetArrayLength(env, timing) != 48) || !enter(id))
        return JNI_FALSE;
    struct evnc_vk_texture_stats stats;
    struct evnc_vk_live_stats live;
    evnc_vk_live_texture_stats(owner, &stats);
    evnc_vk_live_stats(owner, &live);
    const int32_t kind=sparse.capture ? sparse.kind : planned.kind;
    // Snapshot only the metadata belonging to this exact Capture. ACK clears
    // sparse on success. No new JNI call, allocation, or pixel retention.
    const jlong damage[4] = {(jlong)sparse.source_bytes,(jlong)sparse.planned_bytes,
        (jlong)sparse.bounding_bytes,(jlong)sparse.region_count};
    bool confirmed = !flight_pin && (sparse.capture ? evnc_sparse_ack(&sparse,&sparse_bridge,owner,(uint64_t)capture)
        : arena && planned.capture == (uint64_t)capture
        && (planned.kind == 0 || planned.rendered)
        && ack_direct && stats.valid && live.accepting && !live.blocked
        && ack_direct((uint64_t)capture, generation,
            stats.committed_version, stats.submitted_version) == 0);
    if (confirmed) {
        if (arena && timing && kind != 0) {
            // ABI 18: no upload timings. Distinct schema tag in NATIVE_VALID.
            const jlong values[8] = {(jlong)direct_publish_ns,(jlong)direct_draw_ns,0,0,0,0,0,2};
            (*env)->SetLongArrayRegion(env, timing, 11, 8, values);
        }
        if (!arena && timing && kind != 0) {
            struct evnc_vk_upload_timing sample;
            evnc_vk_live_upload_timing(owner, &sample);
            const jlong values[9] = {(jlong)sample.fill_ns, (jlong)sample.flush_ns,
                (jlong)sample.record_ns, (jlong)sample.submit_ns, (jlong)sample.fence_observed_ns,
                (jlong)sample.chunks, (jlong)sample.fences, (jlong)sample.valid, (jlong)sample.fused};
            (*env)->SetLongArrayRegion(env, timing, 11, 9, values);
            const jlong record[6] = {(jlong)sample.record_reset_ns, (jlong)sample.record_begin_ns,
                (jlong)sample.record_transfer_ns, (jlong)sample.record_draw_ns,
                (jlong)sample.record_end_ns, (jlong)sample.record_cpu_ns};
            (*env)->SetLongArrayRegion(env, timing, 21, 6, record);
            const struct evnc_vk_transfer_record_timing *api = &sample.transfer_api;
            const jlong record_detail[15] = {(jlong)sample.record_cache_hits, (jlong)sample.record_cache_builds,
                (jlong)api->to_transfer_ns, (jlong)api->copy_ns, (jlong)api->to_sample_ns,
                (jlong)api->to_transfer_calls, (jlong)api->copy_calls, (jlong)api->to_sample_calls, (jlong)api->valid, (jlong)sample.compute_chunks, (jlong)sample.compute_fixed_draws,
                damage[0],damage[1],damage[2],damage[3]};
            (*env)->SetLongArrayRegion(env, timing, 27, 15, record_detail);
        }
        planned = (struct planned_lease){0};
    }
    pthread_mutex_unlock(&gate);
    return confirmed ? JNI_TRUE : JNI_FALSE;
}
/* Keep the immutable Rust pixel version alive through the fence even
 * if the scheduler cancels its borrowed delivery during a Surface change.
 * BUSY always returns to the timed worker continuation, never a spin loop. */
static void release_pin(void) {
    if (flight_pin) unpin(flight_pin);
    flight_pin = NULL;
    direct_submitted = false;
}

/* Preparation has no Android Surface access: pin and publish on the
 * owner worker before the bounded acquire/submit/present gate. */
JNIEXPORT jint JNICALL JNI_NAME(nativePrepareDirect)(JNIEnv *env,jclass type,jlong id,jlong capture) {
    UNUSED;
    if (capture<=0 || !enter(id)) return INVALID;
    if (!arena || planned.capture!=(uint64_t)capture || !planned.kind || planned.rendered || flight_pin)
        return leave(INVALID);
    enum evnc_vk_live_result ready = evnc_vk_live_poll(owner);
    if (ready != EVNC_LIVE_OK) return leave(ready);
    uint64_t started = monotonic_ns();
    int64_t table = snapshot(planned.capture,generation,arena,&flight_pin);
    if (!flight_pin || table < 0 || table >= UVPP_VERSIONS) return leave(INVALID);
    VkResult result = evnc_uvpp_publish(arena, (uint32_t)table, planned.crop_x,
        planned.crop_y, output_width, output_height);
    if (result != VK_SUCCESS) return leave(EVNC_LIVE_RETIRED);
    uint64_t ended = monotonic_ns();
    direct_publish_ns = started && ended > started ? ended - started : 0;
    return leave(EVNC_LIVE_OK);
}

static enum evnc_vk_live_result direct_present(void) {
    if (!arena || !planned.capture || !planned.kind || planned.rendered || !flight_pin)
        return INVALID;
    // draw() already polls readiness. Only the post-submit steps need a
    // separate fence check to release the immutable slots.
    if (direct_submitted) {
        enum evnc_vk_live_result ready = evnc_vk_live_poll_direct_completion(owner);
        if (ready != EVNC_LIVE_OK) return ready;
        direct_draw_ns = evnc_vk_live_direct_duration_ns(owner);
        if (atomic_load(&arena->lost)) return EVNC_LIVE_RETIRED;
        release_pin();
        planned.rendered = true;
        return EVNC_LIVE_OK;
    }
    enum evnc_vk_live_result ready = evnc_vk_live_direct_draw(owner, planned.target);
    if (ready != EVNC_LIVE_OK) return ready;
    direct_submitted = true;
    return EVNC_LIVE_BUSY;
}

JNIEXPORT jboolean JNICALL JNI_NAME(nativeSurfaceChanged)(JNIEnv *env,jclass type,jlong id) {
    UNUSED;
    if (!enter(id)) return JNI_FALSE;
    bool changed=evnc_vk_live_surface_changed(owner);
    pthread_mutex_unlock(&gate);
    return changed ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeArenaBytes)(JNIEnv *env, jclass type, jlong id) {
    UNUSED;
    if (!enter(id)) return -1;
    jlong bytes = arena ? (jlong)arena->allocation : 0;
    pthread_mutex_unlock(&gate);
    return bytes;
}
JNIEXPORT jint JNICALL JNI_NAME(nativeStep)(JNIEnv *env, jclass type, jlong id, jint operation) {
    UNUSED;
    if (!enter(id)) return INVALID;
    enum evnc_vk_live_result result;
    switch (operation) {
        case 3: result = direct_present(); break;
        case 4:
            evnc_vk_live_retire(owner);
            planned = (struct planned_lease){0};
            sparse = (struct evnc_sparse_lease){0};
            result = EVNC_LIVE_OK;
            break;
        case 5:
            result = evnc_vk_live_close(&owner);
            /* Graphics completion can be proven independently when an
             * ambiguous presentation keeps the Surface in quarantine. */
            if (arena && result != EVNC_LIVE_OK && evnc_vk_live_graphics_released(owner))
                release_pin();
            if (result == EVNC_LIVE_OK) {
                if (arena) {
                    release_pin();
                    evnc_uvpp_release(arena);
                    arena = NULL;
                } else if (evnc_gpu_budget_dispose(budget) == 0) budget = NULL;
                else {stranded = true; result = EVNC_LIVE_BLOCKED;}
            }
            break;
        default: result = INVALID; break;
    }
    return leave(result);
}
JNIEXPORT jboolean JNICALL JNI_NAME(nativeStats)(JNIEnv *env, jclass type, jlong id, jlongArray target) {
    (void)type;
    if (!target || (*env)->GetArrayLength(env, target) != 21 || !enter(id)) return JNI_FALSE;
    struct evnc_vk_live_stats live;
    struct evnc_vk_texture_stats texture;
    evnc_vk_live_stats(owner, &live);
    evnc_vk_live_texture_stats(owner, &texture);
    struct evnc_vk_live_geometry geometry;
    evnc_vk_live_geometry(owner, &geometry);
    const jlong values[21] = {(jlong)texture.committed_version, (jlong)texture.submitted_version,
        (jlong)texture.uploaded_bytes, (jlong)texture.image_bytes, (jlong)texture.staging_bytes,
        (jlong)texture.format, (jlong)texture.valid, (jlong)texture.transaction,
        (jlong)live.in_flight, (jlong)live.pending, (jlong)live.blocked, (jlong)live.vk_result,
        (jlong)geometry.texture_width, (jlong)geometry.texture_height,
        (jlong)geometry.surface_width, (jlong)geometry.surface_height,
        (jlong)geometry.swapchain_width, (jlong)geometry.swapchain_height,
        (jlong)geometry.current_transform, (jlong)geometry.pre_transform, (jlong)geometry.shader_transform};
    (*env)->SetLongArrayRegion(env, target, 0, 21, values);
    pthread_mutex_unlock(&gate);
    return (*env)->ExceptionCheck(env) ? JNI_FALSE : JNI_TRUE;
}
