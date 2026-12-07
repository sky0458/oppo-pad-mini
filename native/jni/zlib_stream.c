/*
 * Persistent system zlib adapter. MIT, oppo-pad-mini contributors.
 * State and all native pointers are confined to one reader-owned direct buffer.
 */
#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <zlib.h>

#define STATE_BYTES (64 * 1024)
#define INPUT_BYTES (32 * 1024)
#define OUTPUT_BYTES (256 * 1024)
#define ALLOC_LIMIT (256 * 1024)
#define MAGIC 0x45564e43u

typedef union { max_align_t alignment; size_t bytes; } allocation_header;
typedef struct {
    uint32_t magic;
    size_t allocated;
    z_stream stream;
    unsigned char input[INPUT_BYTES];
} native_stream;
_Static_assert(sizeof(native_stream) <= STATE_BYTES, "Native zlib state bound");

static voidpf bounded_alloc(voidpf opaque, uInt items, uInt size) {
    native_stream *s = opaque;
    if (!size || items > ALLOC_LIMIT / size) return NULL;
    size_t bytes = (size_t)items * size + sizeof(allocation_header);
    if (bytes > ALLOC_LIMIT || s->allocated > ALLOC_LIMIT - bytes) return NULL;
    allocation_header *p = calloc(1, bytes);
    if (!p) return NULL;
    p->bytes = bytes;
    s->allocated += bytes;
    return p + 1;
}
static void bounded_free(voidpf opaque, voidpf address) {
    if (!address) return;
    native_stream *s = opaque;
    allocation_header *p = (allocation_header *)address - 1;
    s->allocated -= p->bytes;
    free(p);
}
static native_stream *state_buffer(JNIEnv *env, jobject buffer) {
    if (!buffer || (*env)->GetDirectBufferCapacity(env, buffer) < STATE_BYTES) return NULL;
    void *ptr = (*env)->GetDirectBufferAddress(env, buffer);
    return ptr && (uintptr_t)ptr % _Alignof(native_stream) == 0 ? ptr : NULL;
}
static native_stream *active_state(JNIEnv *env, jobject buffer) {
    native_stream *s = state_buffer(env, buffer);
    return s && s->magic == MAGIC ? s : NULL;
}
static jlong packed(int status, unsigned remaining, unsigned produced) {
    return (jlong)(((uint64_t)(uint16_t)status << 48) | ((uint64_t)remaining << 32) | produced);
}

JNIEXPORT jboolean JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativeZlibInflater_nativeInit(
        JNIEnv *env, jclass type, jobject state) {
    (void)type;
    native_stream *s = state_buffer(env, state);
    if (!s || s->magic) return JNI_FALSE;
    memset(s, 0, sizeof(*s));
    s->stream.zalloc = bounded_alloc;
    s->stream.zfree = bounded_free;
    s->stream.opaque = s;
    if (inflateInit(&s->stream) != Z_OK) {
        if (s->stream.state) inflateEnd(&s->stream);
        return JNI_FALSE;
    }
    s->magic = MAGIC;
    return JNI_TRUE;
}
JNIEXPORT jboolean JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativeZlibInflater_nativeFeed(
        JNIEnv *env, jclass type, jobject state, jbyteArray input, jint offset, jint length) {
    (void)type;
    native_stream *s = active_state(env, state);
    if (!s || s->stream.avail_in || !input || offset < 0 || length < 1 || length > INPUT_BYTES
            || (int64_t)offset + length > (*env)->GetArrayLength(env, input)) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, input, offset, length, (jbyte *)s->input);
    if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
    s->stream.next_in = s->input;
    s->stream.avail_in = (uInt)length;
    return JNI_TRUE;
}
JNIEXPORT jlong JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativeZlibInflater_nativeStep(
        JNIEnv *env, jclass type, jobject state, jobject scratch, jbyteArray dest, jint offset, jint length) {
    (void)type;
    native_stream *s = active_state(env, state);
    if (!s || !scratch || offset < 0 || length < 1 || length > OUTPUT_BYTES) return packed(-100, 0, 0);
    unsigned char *buffer = (*env)->GetDirectBufferAddress(env, scratch);
    if (!buffer || (*env)->GetDirectBufferCapacity(env, scratch) < OUTPUT_BYTES) return packed(-100, 0, 0);
    int64_t end = (int64_t)offset + length;
    if (dest ? end > (*env)->GetArrayLength(env, dest) : end > OUTPUT_BYTES) return packed(-100, 0, 0);
    s->stream.next_out = buffer + (dest ? 0 : offset);
    s->stream.avail_out = (uInt)length;
    int status = inflate(&s->stream, Z_NO_FLUSH);
    unsigned produced = (unsigned)length - s->stream.avail_out;
    // Retain only input state: the caller owns the output buffer.
    s->stream.next_out = NULL;
    s->stream.avail_out = 0;
    if (dest && produced && (status == Z_OK || status == Z_STREAM_END || status == Z_BUF_ERROR))
        (*env)->SetByteArrayRegion(env, dest, offset, (jsize)produced, (jbyte *)buffer);
    return packed(status, s->stream.avail_in, produced);
}
JNIEXPORT void JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativeZlibInflater_nativeClose(
        JNIEnv *env, jclass type, jobject state) {
    (void)type;
    native_stream *s = active_state(env, state);
    if (!s) return;
    inflateEnd(&s->stream);
    s->magic = 0;
}
