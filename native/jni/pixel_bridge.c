/*
 * JNI adapter for Rust pixel kernels. MIT, oppo-pad-mini contributors.
 * Only bounded Get/SetArrayRegion copies; no pinning, callbacks, handles or retained pointers.
 */
#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include <limits.h>
#include <stdlib.h>

#define INPUT_BYTES (256 * 1024)
#define MAX_ROW_PIXELS 16384
#define SCRATCH_BYTES (3 * INPUT_BYTES + 4 * MAX_ROW_PIXELS)
#define STATE_BYTES (64 * 1024)

extern int32_t evnc_convert(uint32_t format, const uint8_t *src, uint32_t *dst, size_t count);
extern uint64_t evnc_merge_row(uint32_t format, const uint8_t *src, uint32_t *dst, size_t count);

JNIEXPORT jint JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativePixelBridge_nativeVersion(JNIEnv *env, jclass type) {
    (void)env;
    (void)type;
#if defined(__aarch64__)
    return 2;
#else
    return 1;
#endif
}

/* Buffers are private to the Java owner. Never expose a slice beyond its lifetime. */
JNIEXPORT jobject JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativePixelBridge_nativeAllocate(
        JNIEnv *env, jclass type, jint bytes) {
    (void)type;
    if (bytes != SCRATCH_BYTES && bytes != STATE_BYTES) return NULL;
    void *memory = calloc(1, (size_t)bytes);
    if (!memory) return NULL;
    jobject buffer = (*env)->NewDirectByteBuffer(env, memory, bytes);
    if (!buffer) free(memory);
    return buffer;
}

JNIEXPORT void JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativePixelBridge_nativeFree(
        JNIEnv *env, jclass type, jobject buffer) {
    (void)type;
    if (!buffer) return;
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    if (capacity == SCRATCH_BYTES || capacity == STATE_BYTES)
        free((*env)->GetDirectBufferAddress(env, buffer));
}

typedef struct {
    uint32_t left, right, top, bottom;
} damage_bounds;

static void record(damage_bounds *b, uint32_t left, uint32_t right, uint32_t row) {
    if (left < b->left) b->left = left;
    if (right > b->right) b->right = right;
    if (row < b->top) b->top = row;
    b->bottom = row + 1;
}

static jlong encode(damage_bounds b) {
    if (b.bottom == 0) return 0;
    return (jlong)(((uint64_t)b.left << 48) | ((uint64_t)b.right << 32)
                   | ((uint64_t)b.top << 16) | b.bottom);
}

/* A full-width strip is contiguous in the canonical surface. Reuse the existing
 * converted-pixel scratch as its comparison baseline. Only one JNI read is needed.
 * Changed spans are disjoint and written in ascending order; adjacent spans coalesce
 * without copying an unchanged gap. No additional memory or array pinning. */
static jlong compare_contiguous(JNIEnv *env, jintArray dst, jint offset, jint width,
                                jint rows, jint format, const uint8_t *source, uint32_t *pixels) {
    (*env)->GetIntArrayRegion(env, dst, offset, width * rows, (jint *)pixels);
    if ((*env)->ExceptionCheck(env)) return -1;
    damage_bounds b = {(uint32_t)width, 0, (uint32_t)rows, 0};
    jint run_start = -1, run_end = 0;
    for (jint row = 0; row < rows; row++) {
        jint at = row * width;
        uint64_t range = evnc_merge_row((uint32_t)format, source + (size_t)at * (size_t)format,
                                        pixels + at, (size_t)width);
        if (!range) continue;
        jint left = (jint)(range >> 32), right = (jint)(range & UINT32_MAX);
        record(&b, (uint32_t)left, (uint32_t)right, (uint32_t)row);
        jint start = at + left, end = at + right;
        if (run_start >= 0 && start != run_end) {
            (*env)->SetIntArrayRegion(env, dst, offset + run_start, run_end - run_start,
                                      (jint *)(pixels + run_start));
            if ((*env)->ExceptionCheck(env)) return -1;
            run_start = start;
        } else if (run_start < 0) {
            run_start = start;
        }
        run_end = end;
    }
    if (run_start >= 0) {
        (*env)->SetIntArrayRegion(env, dst, offset + run_start, run_end - run_start,
                                  (jint *)(pixels + run_start));
        if ((*env)->ExceptionCheck(env)) return -1;
    }
    return encode(b);
}

static jlong apply_rows(JNIEnv *env, jintArray dst, jint offset, jint stride, jint width,
                        jint rows, jint format, jboolean compare, const uint8_t *source,
                        uint32_t *pixels, uint32_t *previous) {
    damage_bounds b = {(uint32_t)width, 0, (uint32_t)rows, 0};
    if (compare && stride == width) {
        return compare_contiguous(env, dst, offset, width, rows, format, source, pixels);
    }
    if (!compare && stride == width) {
        (*env)->SetIntArrayRegion(env, dst, offset, width * rows, (jint *)pixels);
        return 0; /* Pending Java exception, if any, propagates. */
    }
    for (jint row = 0; row < rows; row++) {
        uint32_t *line = pixels + (size_t)row * (size_t)width;
        jint at = offset + row * stride;
        jint left = 0, right = width;
        if (compare) {
            (*env)->GetIntArrayRegion(env, dst, at, width, (jint *)previous);
            if ((*env)->ExceptionCheck(env)) return -1;
            const uint8_t *raw = source + (size_t)row * (size_t)width * (size_t)format;
            uint64_t range = evnc_merge_row((uint32_t)format, raw, previous, (size_t)width);
            if (range == 0) continue;
            line = previous;
            left = (jint)(range >> 32);
            right = (jint)(range & UINT32_MAX);
            record(&b, (uint32_t)left, (uint32_t)right, (uint32_t)row);
        }
        (*env)->SetIntArrayRegion(env, dst, at + left, right - left, (jint *)(line + left));
        if ((*env)->ExceptionCheck(env)) return -1;
    }
    return encode(b);
}

JNIEXPORT jlong JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativePixelBridge_nativeWrite(
        JNIEnv *env, jclass type, jbyteArray src, jintArray dst, jint offset, jint stride,
        jint width, jint rows, jint format, jboolean compare, jobject scratch) {
    (void)type;
    if (!dst || !scratch || offset < 0 || width <= 0 || width > MAX_ROW_PIXELS
            || rows <= 0 || rows > 65535 || stride < width || (format != 2 && format != 4)) return -1;
    int64_t count = (int64_t)width * rows;
    int64_t bytes = count * format;
    int64_t end = (int64_t)offset + (int64_t)(rows - 1) * stride + width;
    if (bytes > INPUT_BYTES || (src && bytes > (*env)->GetArrayLength(env, src))
            || end > (*env)->GetArrayLength(env, dst)) return -1;
    uint8_t *buffer = (*env)->GetDirectBufferAddress(env, scratch);
    if (!buffer || (uintptr_t)buffer % _Alignof(uint32_t)
            || (*env)->GetDirectBufferCapacity(env, scratch) < SCRATCH_BYTES) return -1;
    uint32_t *pixels = (uint32_t *)(buffer + INPUT_BYTES);
    uint32_t *previous = (uint32_t *)(buffer + 3 * INPUT_BYTES);
    if (src) {
        (*env)->GetByteArrayRegion(env, src, 0, (jsize)bytes, (jbyte *)buffer);
        if ((*env)->ExceptionCheck(env)) return -1;
    }
    if (!compare && !evnc_convert((uint32_t)format, buffer, pixels, (size_t)count)) return -1;
    return apply_rows(env, dst, offset, stride, width, rows, format, compare, buffer, pixels, previous);
}
