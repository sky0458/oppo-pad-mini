// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include <stdint.h>
#include <stddef.h>

enum { OK = 1, WAIT = 0, BAD = -2, AVC_KEY = 1, LIMIT_CODEC_INPUT = 8388608, LIMIT_CSD = 67584 };
typedef struct {
    int64_t lease, codec, pts, len, sync, mime, format;
} offer;
typedef int32_t (*codec_input)(void *, size_t, int64_t, int32_t);
typedef int32_t (*platform_commit)(void *);

extern int64_t pad_hp_open(const uint8_t *, size_t, const uint8_t *, size_t,
    const uint8_t *, size_t, const uint8_t *, size_t, int32_t);
extern int32_t pad_hp_status(int64_t);
extern int32_t pad_hp_choose(int64_t, int32_t);
extern void pad_hp_cancel(int64_t);
extern int32_t pad_hp_retire(int64_t);
extern int32_t pad_hp_offer(int64_t, offer *);
extern int32_t pad_hp_csd(int64_t, int64_t, int32_t, uint8_t *, size_t);
extern int64_t pad_hp_bind(int64_t, int64_t);
extern int32_t pad_hp_submit(int64_t, int64_t, int64_t, uint8_t *, size_t, void *, codec_input);
extern int32_t pad_hp_release_output(int64_t, int64_t, int64_t, void *, platform_commit);
extern int64_t pad_hp_rendered(int64_t, int64_t, int64_t);
extern int32_t pad_hp_reveal(int64_t, int64_t, int64_t, void *, platform_commit);
extern int32_t pad_hp_current(int64_t, int64_t);
extern int32_t pad_hp_retire_codec(int64_t, int64_t);
extern int32_t pad_hp_bad_format(int64_t, int64_t);
#ifdef PAD_HP_LOCAL_FIXTURE
extern int64_t pad_hp_fixture(const uint8_t *, size_t, const uint8_t *, size_t);
extern int32_t pad_hp_feed_fixture(int64_t, const uint8_t *, size_t, int64_t, int32_t, int64_t);
extern int64_t pad_hp_fixture_release_output(int64_t, int64_t, int64_t, int64_t, void *, platform_commit);
extern int64_t pad_hp_fixture_rendered(int64_t, int64_t, int64_t, int64_t);
extern int32_t pad_hp_fixture_reveal(int64_t, int64_t, int64_t, int64_t, void *, platform_commit);
#endif

static jmethodID queue_input, run_local;
#ifdef PAD_HP_LOCAL_FIXTURE
static jmethodID release_tagged_output;
#else
static jmethodID release_output;
#endif

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *e = NULL;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass codec = (*e)->FindClass(e, "android/media/MediaCodec");
    if (codec == NULL) return JNI_ERR;
    jclass predicate = (*e)->FindClass(e, "java/util/function/BooleanSupplier");
    if (predicate == NULL) return JNI_ERR;
    queue_input = (*e)->GetMethodID(e, codec, "queueInputBuffer", "(IIIJI)V");
    if (queue_input == NULL) return JNI_ERR;
#ifdef PAD_HP_LOCAL_FIXTURE
    release_tagged_output = (*e)->GetMethodID(e, codec, "releaseOutputBuffer", "(IJ)V");
    if (release_tagged_output == NULL) return JNI_ERR;
#else
    release_output = (*e)->GetMethodID(e, codec, "releaseOutputBuffer", "(IZ)V");
    if (release_output == NULL) return JNI_ERR;
#endif
    run_local = (*e)->GetMethodID(e, predicate, "getAsBoolean", "()Z");
    return run_local == NULL ? JNI_ERR : JNI_VERSION_1_6;
}

#define HP(name) Java_io_github_externalvnc_hpbridge_HpNative_##name

#ifndef PAD_HP_LOCAL_FIXTURE
static void erase(void *ptr, size_t size) {
    volatile uint8_t *p = ptr;
    while (size-- != 0) *p++ = 0;
}
#endif

static size_t bytes(JNIEnv *e, jbyteArray a, uint8_t *out, size_t cap) {
    if (a == NULL) return 0;
    jsize len = (*e)->GetArrayLength(e, a);
    if (len <= 0 || (size_t)len > cap) return 0;
    (*e)->GetByteArrayRegion(e, a, 0, len, (jbyte *)out);
    return (*e)->ExceptionCheck(e) ? 0 : (size_t)len;
}

static uint8_t *direct(JNIEnv *e, jobject target, size_t maximum, size_t *len) {
    if (target == NULL) return NULL;
    jlong capacity = (*e)->GetDirectBufferCapacity(e, target);
    if (capacity <= 0) return NULL;
    *len = capacity > (jlong)maximum ? maximum : (size_t)capacity;
    return (*e)->GetDirectBufferAddress(e, target);
}

JNIEXPORT jlong JNICALL HP(open)(JNIEnv *e, jclass cls, jbyteArray endpoint,
    jbyteArray pin, jbyteArray account, jbyteArray password, jint codecs) {
    (void)cls;
#ifdef PAD_HP_LOCAL_FIXTURE
    // Even a direct JNI call in the local validation application must not
    // reach network setup, in addition to its lack of Internet permission.
    (void)e; (void)endpoint; (void)pin; (void)account; (void)password; (void)codecs;
    return BAD;
#else
    uint8_t ip[64], fp[32], user[255], secret[512];
    int64_t result = BAD;
    size_t i = bytes(e, endpoint, ip, sizeof ip);
    if (i != 0) {
        size_t p = bytes(e, pin, fp, sizeof fp);
        if (p == sizeof fp) {
            size_t u = bytes(e, account, user, sizeof user);
            if (u != 0) {
                size_t s = bytes(e, password, secret, sizeof secret);
                if (s != 0) result = pad_hp_open(ip, i, fp, p, user, u, secret, s, codecs);
            }
        }
    }
    erase(secret, sizeof secret);
    erase(user, sizeof user);
    return (jlong)result;
#endif
}

JNIEXPORT jint JNICALL HP(status)(JNIEnv *e, jclass cls, jlong id) {
    (void)e; (void)cls; return pad_hp_status(id);
}
JNIEXPORT jint JNICALL HP(choose)(JNIEnv *e, jclass cls, jlong id, jint choice) {
    (void)e; (void)cls; return pad_hp_choose(id, choice);
}
JNIEXPORT void JNICALL HP(cancel)(JNIEnv *e, jclass cls, jlong id) {
    (void)e; (void)cls; pad_hp_cancel(id);
}
JNIEXPORT jint JNICALL HP(retire)(JNIEnv *e, jclass cls, jlong id) {
    (void)e; (void)cls; return pad_hp_retire(id);
}
JNIEXPORT jint JNICALL HP(poll)(JNIEnv *e, jclass cls, jlong id, jlongArray target) {
    (void)cls;
    if (target == NULL || (*e)->GetArrayLength(e, target) != 7) return BAD;
    offer o;
    int32_t rc = pad_hp_offer(id, &o);
    if (rc == OK) {
        const jlong values[] = { o.lease, o.codec, o.pts, o.len, o.sync, o.mime, o.format };
        (*e)->SetLongArrayRegion(e, target, 0, 7, values);
    }
    return rc;
}
JNIEXPORT jint JNICALL HP(csd)(JNIEnv *e, jclass cls, jlong id, jlong lease,
    jint kind, jobject target) {
    (void)cls;
    size_t n = 0;
    uint8_t *p = direct(e, target, LIMIT_CSD, &n);
    return p == NULL ? BAD : pad_hp_csd(id, lease, kind, p, n);
}
JNIEXPORT jlong JNICALL HP(bind)(JNIEnv *e, jclass cls, jlong id, jlong lease) {
    (void)e; (void)cls; return pad_hp_bind(id, lease);
}

typedef struct {
    JNIEnv *env;
    jobject object;
    jint index;
} callback;

typedef struct {
    callback cb;
    jlong offered_media_pts;
    jlong codec_ticket_pts;
} input_callback;

static int32_t put_input(void *ptr, size_t n, int64_t pts, int32_t sync) {
    input_callback *in = ptr;
    callback *c = &in->cb;
    JNIEnv *e = c->env;
    if (n == 0 || n > LIMIT_CODEC_INPUT || pts < 0) return BAD;
    jlong codec_pts = (jlong)pts;
#ifdef PAD_HP_LOCAL_FIXTURE
    // The decoder lease and Rust ledger keep original media PTS. Only the
    // actual fixture codec submit uses the separate observed ticket domain.
    if (in->offered_media_pts != pts || in->codec_ticket_pts <= pts
        || in->codec_ticket_pts - pts != INT64_C(1000000)) return BAD;
    codec_pts = in->codec_ticket_pts;
#endif
    (*e)->CallVoidMethod(e, c->object, queue_input, c->index, 0, (jint)n, codec_pts,
        sync != 0 ? AVC_KEY : 0);
    return (*e)->ExceptionCheck(e) ? BAD : OK;
}

typedef struct {
    callback cb;
    jlong surface_ns;
} release_callback;

static int32_t put_output(void *ptr) {
    release_callback *r = ptr;
    callback *c = &r->cb;
    JNIEnv *e = c->env;
#ifdef PAD_HP_LOCAL_FIXTURE
    (*e)->CallVoidMethod(e, c->object, release_tagged_output, c->index, r->surface_ns);
#else
    (*e)->CallVoidMethod(e, c->object, release_output, c->index, JNI_TRUE);
#endif
    return (*e)->ExceptionCheck(e) ? BAD : OK;
}

static int32_t apply_view(void *ptr) {
    callback *c = ptr;
    JNIEnv *e = c->env;
    jboolean applied = (*e)->CallBooleanMethod(e, c->object, run_local);
    return (*e)->ExceptionCheck(e) ? BAD : applied == JNI_TRUE ? OK : WAIT;
}

JNIEXPORT jint JNICALL HP(submit)(JNIEnv *e, jclass cls, jlong id, jlong binding,
    jlong lease, jobject codec, jint slot, jobject target, jlong media_pts, jlong codec_pts) {
    (void)cls;
    if (codec == NULL || slot < 0) return BAD;
    size_t n = 0;
    uint8_t *p = direct(e, target, LIMIT_CODEC_INPUT, &n);
    input_callback c = { { e, codec, slot }, media_pts, codec_pts };
    return p == NULL ? BAD : pad_hp_submit(id, binding, lease, p, n, &c, put_input);
}
JNIEXPORT jlong JNICALL HP(releaseOutput)(JNIEnv *e, jclass cls, jlong id,
    jlong binding, jlong pts, jobject codec, jint slot, jlong surface_ns, jlong consumed_first) {
    (void)cls;
    if (codec == NULL || slot < 0) return BAD;
    release_callback r = { { e, codec, slot }, surface_ns };
#ifdef PAD_HP_LOCAL_FIXTURE
    if (surface_ns <= 0 || consumed_first < 0) return BAD;
    // Only the platform uses the independent clock tag. The Rust gate
    // tracks the original codec PTS and actual completed release.
    return pad_hp_fixture_release_output(id, binding, pts, consumed_first, &r, put_output);
#else
    if (surface_ns != 0 || consumed_first != 0) return BAD;
    return pad_hp_release_output(id, binding, pts, &r, put_output);
#endif
}
JNIEXPORT jlong JNICALL HP(rendered)(JNIEnv *e, jclass cls, jlong id, jlong binding, jlong pts, jlong release) {
    (void)e; (void)cls;
#ifdef PAD_HP_LOCAL_FIXTURE
    if (release <= 0) return BAD;
    return pad_hp_fixture_rendered(id, binding, pts, release);
#else
    if (release != 0) return BAD;
    return pad_hp_rendered(id, binding, pts);
#endif
}
JNIEXPORT jint JNICALL HP(reveal)(JNIEnv *e, jclass cls, jlong id, jlong binding,
    jlong receipt, jlong visible_release, jobject apply) {
    (void)cls;
    if (apply == NULL) return BAD;
    callback c = { e, apply, 0 };
#ifdef PAD_HP_LOCAL_FIXTURE
    if (visible_release <= 0) return BAD;
    return pad_hp_fixture_reveal(id, binding, receipt, visible_release, &c, apply_view);
#else
    if (visible_release != 0) return BAD;
    return pad_hp_reveal(id, binding, receipt, &c, apply_view);
#endif
}
JNIEXPORT jint JNICALL HP(current)(JNIEnv *e, jclass cls, jlong id, jlong binding) {
    (void)e; (void)cls; return pad_hp_current(id, binding);
}
JNIEXPORT jint JNICALL HP(retireCodec)(JNIEnv *e, jclass cls, jlong id, jlong binding) {
    (void)e; (void)cls; return pad_hp_retire_codec(id, binding);
}
JNIEXPORT jint JNICALL HP(badFormat)(JNIEnv *e, jclass cls, jlong id, jlong lease) {
    (void)e; (void)cls; return pad_hp_bad_format(id, lease);
}

#ifdef PAD_HP_LOCAL_FIXTURE
JNIEXPORT jlong JNICALL HP(openFixture)(JNIEnv *e, jclass cls, jbyteArray sps, jbyteArray pps) {
    (void)cls;
    uint8_t s[16384], p[16384];
    size_t n = bytes(e, sps, s, sizeof s);
    if (n == 0) return BAD;
    size_t m = bytes(e, pps, p, sizeof p);
    return m == 0 ? BAD : pad_hp_fixture(s, n, p, m);
}
JNIEXPORT jint JNICALL HP(feedFixture)(JNIEnv *e, jclass cls, jlong id, jobject data,
    jint n, jlong pts, jboolean sync, jlong generation) {
    (void)cls;
    size_t size = 0;
    uint8_t *p = direct(e, data, 65536, &size);
    return p == NULL || n <= 0 || size < (size_t)n
        ? BAD : pad_hp_feed_fixture(id, p, (size_t)n, pts, sync != 0, generation);
}
#endif
