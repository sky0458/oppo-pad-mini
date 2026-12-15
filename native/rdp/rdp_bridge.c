/* SPDX-License-Identifier: MIT
 * FreeRDP client adapter. The Java transport owns the protocol thread and
 * drains asynchronous wake/abort users before freeing the native handle.
 */
#include "runtime_home.h"
#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <freerdp/freerdp.h>
#include <freerdp/error.h>
#include <freerdp/gdi/gdi.h>
#include <freerdp/input.h>
#include <freerdp/settings.h>
#include <freerdp/update.h>
#include <winpr/synch.h>
#include <winpr/crt.h>
#include <winpr/string.h>
#include <winpr/wlog.h>
#include <pthread.h>
#include <limits.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define JNI_RDP(name) Java_io_github_externalvnc_repo_manager_rdp_RdpNativeBridge_##name
#define MAX_W 1920u
#define MAX_H 1080u
#define MAX_CERT (64u * 1024u)
#define NO_REDIRECT_ADDRESS_LOOKUP 0x07u

/* JNI status values, mirrored by RdpFailures. No upstream strings or peer data cross this boundary. */
enum rdp_connect_result {
    RDP_CONNECTED = 0,
    RDP_AUTH_REJECTED = -2,
    RDP_CERTIFICATE_REJECTED = -3,
    RDP_NEGOTIATION_FAILED = -4,
    RDP_CONNECTION_FAILED = -5,
    RDP_REDIRECTION_REJECTED = -6,
    RDP_DNS_FAILED = -7,
    RDP_TCP_FAILED = -8,
    RDP_TLS_FAILED = -9,
    RDP_ACCOUNT_POLICY_DENIED = -10,
    RDP_SESSION_INIT_FAILED = -11,
    RDP_NLA_UNAVAILABLE = -12,
    RDP_AUTHENTICATION_FAILED = -13,
    RDP_GRAPHICS_INIT_FAILED = -14,
};

struct bridge {
    rdpContext base; /* first; FreeRDP allocates ContextSize bytes */
    JavaVM *vm;
    jobject verifier;
    jmethodID verify;
    HANDLE command;
    char *endpoint;
    UINT16 port;
    pBitmapUpdate bitmap;
    pScrBlt screen_copy;
    uint64_t *coverage;
    uint32_t w, h, missing;
    uint64_t serial;
    enum rdp_connect_result post_connect_result;
    atomic_bool stopped;
    bool rejected, redirect_rejected, certificate_ok, connected;
};

static struct bridge *bridge(jlong handle) { return (struct bridge *)(uintptr_t)handle; }
static bool size_ok(uint32_t w, uint32_t h) { return w && h && w <= MAX_W && h <= MAX_H; }

static int certificate(freerdp *instance, const BYTE *pem, size_t len, const char *host, UINT16 port, DWORD flags) {
    struct bridge *b = (struct bridge *)instance->context;
    JNIEnv *env = NULL;
    bool accepted = false;
    b->certificate_ok = false;
    if (b->rejected || (flags & (VERIFY_CERT_FLAG_GATEWAY | VERIFY_CERT_FLAG_REDIRECT | VERIFY_CERT_FLAG_HTTP)))
        goto done;
    if (!host || !b->endpoint || strcmp(host, b->endpoint) || port != b->port
            || !pem || len == 0 || len > MAX_CERT || (*b->vm)->GetEnv(b->vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK)
        goto done;
    jbyteArray chain = (*env)->NewByteArray(env, (jsize)len);
    jstring name = (*env)->ExceptionCheck(env) ? NULL : (*env)->NewStringUTF(env, host);
    if (chain && name) {
        (*env)->SetByteArrayRegion(env, chain, 0, (jsize)len, (const jbyte *)pem);
        if (!(*env)->ExceptionCheck(env))
            accepted = (*env)->CallBooleanMethod(env, b->verifier, b->verify, chain, name, port) == JNI_TRUE;
    }
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        accepted = false;
    }
    if (chain) (*env)->DeleteLocalRef(env, chain);
    if (name) (*env)->DeleteLocalRef(env, name);
done:
    b->certificate_ok = accepted;
    if (!accepted) b->rejected = true;
    return accepted ? 2 : 0; // Positive trust exists only in this native connection.
}

static BOOL reject_redirect(freerdp *instance) {
    struct bridge *b = (struct bridge *)instance->context;
    b->redirect_rejected = true;
    b->certificate_ok = false;
    return FALSE;
}

static void cover(struct bridge *b, uint32_t start, uint32_t end) {
    while (start < end) {
        uint32_t take = 64u - (start % 64u);
        if (take > end - start) take = end - start;
        uint64_t bits = (UINT64_MAX >> (64u - take)) << (start % 64u);
        uint64_t *word = &b->coverage[start / 64u];
        b->missing -= (uint32_t)__builtin_popcountll(bits & ~*word);
        *word |= bits;
        start += take;
    }
}

static bool covered(const struct bridge *b, uint32_t start, uint32_t end) {
    while (start < end) {
        uint32_t take = 64u - (start % 64u);
        if (take > end - start) take = end - start;
        uint64_t bits = (UINT64_MAX >> (64u - take)) << (start % 64u);
        if ((b->coverage[start / 64u] & bits) != bits) return false;
        start += take;
    }
    return true;
}

static BOOL screen_copy(rdpContext *ctx, const SCRBLT_ORDER *order) {
    struct bridge *b = (struct bridge *)ctx;
    // A copy must not overwrite previously proved pixels with pixels from
    // the uninitialized part of the initial (or resized) framebuffer.
    if (b->missing) {
        if (order->nXSrc < 0 || order->nYSrc < 0 || order->nWidth <= 0 || order->nHeight <= 0 ||
            order->nXSrc > (int32_t)b->w - order->nWidth ||
            order->nYSrc > (int32_t)b->h - order->nHeight) return FALSE;
        for (int32_t y = 0; y < order->nHeight; ++y) {
            uint32_t start = (uint32_t)(order->nYSrc + y) * b->w + (uint32_t)order->nXSrc;
            if (!covered(b, start, start + (uint32_t)order->nWidth)) return FALSE;
        }
    }
    return b->screen_copy(ctx, order);
}

static BOOL bitmap_update(rdpContext *ctx, const BITMAP_UPDATE *bitmap) {
    struct bridge *b = (struct bridge *)ctx;
    if (!bitmap || (bitmap->number && !bitmap->rectangles)) return FALSE;
    for (uint32_t i = 0; i < bitmap->number; ++i) {
        const BITMAP_DATA *d = &bitmap->rectangles[i];
        if (d->destLeft > d->destRight || d->destTop > d->destBottom ||
                d->destRight >= b->w || d->destBottom >= b->h ||
                d->width < d->destRight - d->destLeft + 1 ||
                d->height < d->destBottom - d->destTop + 1 ||
                d->width > MAX_W + 3 || d->height > MAX_H) return FALSE;
    }
    if (!b->bitmap(ctx, bitmap)) return FALSE;
    // Full coverage must come from decoded bitmap data, never from a dirty
    // bounding box, a refresh request, or a copy out of uninitialized GDI.
    if (!b->missing) return TRUE;
    for (uint32_t i = 0; i < bitmap->number; ++i) {
        const BITMAP_DATA *d = &bitmap->rectangles[i];
        for (uint32_t y = d->destTop; y <= d->destBottom; ++y)
            cover(b, y * b->w + d->destLeft, y * b->w + d->destRight + 1u);
    }
    return TRUE;
}

static HGDI_WND window_region(rdpContext *ctx) {
    return ctx->gdi->primary->hdc->hwnd;
}

static BOOL begin_paint(rdpContext *ctx) {
    HGDI_WND region = window_region(ctx);
    region->invalid->null = TRUE;
    region->ninvalid = 0;
    return TRUE;
}

static BOOL end_paint(rdpContext *ctx) {
    struct bridge *b = (struct bridge *)ctx;
    if (b->missing || !window_region(ctx)->ninvalid) return TRUE;
    if (b->serial == INT64_MAX) return FALSE;
    ++b->serial;
    return TRUE;
}

static void reset_coverage(struct bridge *b, uint32_t w, uint32_t h) {
    b->w = w;
    b->h = h;
    b->missing = w * h;
    memset(b->coverage, 0, ((b->missing + 63u) / 64u) * sizeof(*b->coverage));
}

static BOOL resize(rdpContext *ctx) {
    struct bridge *b = (struct bridge *)ctx;
    uint32_t w = freerdp_settings_get_uint32(ctx->settings, FreeRDP_DesktopWidth);
    uint32_t h = freerdp_settings_get_uint32(ctx->settings, FreeRDP_DesktopHeight);
    if (!size_ok(w, h) || !gdi_resize(ctx->gdi, w, h)) return FALSE;
    reset_coverage(b, w, h);
    return TRUE;
}

static BOOL post_connect(freerdp *instance) {
    rdpContext *ctx = instance->context;
    struct bridge *b = (struct bridge *)ctx;
    uint32_t w = freerdp_settings_get_uint32(ctx->settings, FreeRDP_DesktopWidth);
    uint32_t h = freerdp_settings_get_uint32(ctx->settings, FreeRDP_DesktopHeight);
    // MS-RDPBCGR selectedProtocol: HYBRID (2), HYBRID_EX (8).
    UINT32 protocol = freerdp_settings_get_uint32(ctx->settings, FreeRDP_SelectedProtocol);
    b->post_connect_result = RDP_CERTIFICATE_REJECTED;
    if (!b->certificate_ok) return FALSE;
    b->post_connect_result = RDP_NLA_UNAVAILABLE;
    if (protocol != 2 && protocol != 8) return FALSE;
    b->post_connect_result = RDP_GRAPHICS_INIT_FAILED;
    if (!size_ok(w, h) || !gdi_init(instance, PIXEL_FORMAT_RGBA32)) return FALSE;
    reset_coverage(b, w, h);
    b->bitmap = ctx->update->BitmapUpdate;
    b->screen_copy = ctx->update->primary->ScrBlt;
    if (!b->bitmap || !b->screen_copy) return FALSE;
    ctx->update->BitmapUpdate = bitmap_update;
    ctx->update->primary->ScrBlt = screen_copy;
    ctx->update->BeginPaint = begin_paint;
    ctx->update->EndPaint = end_paint;
    ctx->update->DesktopResize = resize;
    b->post_connect_result = RDP_CONNECTED;
    return TRUE;
}

static bool set_text(JNIEnv *env, rdpSettings *s, FreeRDP_Settings_Keys_String key, jstring value) {
    if (!value) return false;
    const jsize len = (*env)->GetStringLength(env, value);
    WCHAR wide[1025] = {0};
    if (len > 1024) return false;
    _Static_assert(sizeof(WCHAR) == sizeof(jchar), "JNI UTF-16");
    (*env)->GetStringRegion(env, value, 0, len, (jchar *)wide);
    bool ok = false;
    if (!(*env)->ExceptionCheck(env)) {
        bool no_embedded_nul = true;
        for (jsize i = 0; i < len; ++i) no_embedded_nul &= wide[i] != 0;
        if (no_embedded_nul) {
            size_t size = 0;
            char *text = ConvertWCharToUtf8Alloc(wide, &size);
            if (text) {
                ok = freerdp_settings_set_string(s, key, text);
                SecureZeroMemory(text, size);
                free(text);
            }
        }
    }
    SecureZeroMemory(wide, sizeof(wide));
    return ok;
}

static bool configure(rdpSettings *s, jint port, jint w, jint h, const char *private_directory) {
    const FreeRDP_Settings_Keys_Bool off[] = { FreeRDP_TlsSecurity, FreeRDP_RdpSecurity,
        FreeRDP_RdstlsSecurity, FreeRDP_AadSecurity, FreeRDP_IgnoreCertificate,
        FreeRDP_AutoAcceptCertificate, FreeRDP_GatewayEnabled, FreeRDP_SupportGraphicsPipeline,
        FreeRDP_DynamicResolutionUpdate, FreeRDP_DeviceRedirection, FreeRDP_RedirectClipboard,
        FreeRDP_SupportDynamicChannels, FreeRDP_AudioPlayback, FreeRDP_AudioCapture, FreeRDP_AsyncUpdate,
        FreeRDP_AutoReconnectionEnabled, FreeRDP_SupportMultitransport, FreeRDP_SupportMultitransportUdp };
    for (size_t i = 0; i < sizeof(off) / sizeof(off[0]); ++i)
        if (!freerdp_settings_set_bool(s, off[i], FALSE)) return false;
    // In the pinned connection.c a set bit skips each address family before Redirect
    // runs. Skip all families to prevent even DNS lookup of a server-supplied target.
    return freerdp_settings_set_string(s, FreeRDP_HomePath, private_directory) &&
           freerdp_settings_set_string(s, FreeRDP_ConfigPath, private_directory) &&
           freerdp_settings_set_string(s, FreeRDP_ActionScript, NULL) &&
           freerdp_settings_set_uint32(s, FreeRDP_RedirectionPreferType, NO_REDIRECT_ADDRESS_LOOKUP) &&
           freerdp_settings_set_uint32(s, FreeRDP_ProxyType, PROXY_TYPE_IGNORE) &&
           freerdp_settings_set_uint32(s, FreeRDP_MultitransportFlags, 0) &&
           freerdp_settings_set_bool(s, FreeRDP_NlaSecurity, TRUE) &&
           freerdp_settings_set_bool(s, FreeRDP_ExtSecurity, TRUE) &&
           freerdp_settings_set_bool(s, FreeRDP_NegotiateSecurityLayer, TRUE) &&
           freerdp_settings_set_bool(s, FreeRDP_Authentication, TRUE) &&
           freerdp_settings_set_bool(s, FreeRDP_ExternalCertificateManagement, TRUE) &&
           freerdp_settings_set_uint32(s, FreeRDP_ServerPort, (UINT32)port) &&
           freerdp_settings_set_uint32(s, FreeRDP_DesktopWidth, (UINT32)w) &&
           freerdp_settings_set_uint32(s, FreeRDP_DesktopHeight, (UINT32)h) &&
           freerdp_settings_set_uint32(s, FreeRDP_ColorDepth, 32);
}

static void close_bridge(JNIEnv *env, struct bridge *b) {
    freerdp *instance = b->base.instance;
    if (b->connected) freerdp_disconnect(instance);
    if (b->base.gdi) gdi_free(instance);
    if (b->command) CloseHandle(b->command);
    if (b->verifier) (*env)->DeleteGlobalRef(env, b->verifier);
    free(b->coverage);
    free(b->endpoint);
    freerdp_context_free(instance);
    freerdp_free(instance);
}

JNIEXPORT jint JNICALL JNI_RDP(nativeVersion)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return 4;
}

static pthread_once_t log_setup = PTHREAD_ONCE_INIT;
static void disable_upstream_logs(void) {
    // This WinPR instance is statically linked inside the private DSO.
    // Java reports only controlled error classes.
    WLog_SetLogLevel(WLog_GetRoot(), WLOG_OFF);
}

static jlong open_bridge(JNIEnv *env, jstring host, jint port, jstring user, jstring domain, jstring password,
                         jint w, jint h, jobject verifier, const char *private_directory) {
    pthread_once(&log_setup, disable_upstream_logs);
    freerdp *instance = freerdp_new();
    if (!instance) return 0;
    instance->ContextSize = sizeof(struct bridge);
    if (!freerdp_context_new(instance)) { freerdp_free(instance); return 0; }
    struct bridge *b = (struct bridge *)instance->context;
    atomic_init(&b->stopped, false);
    instance->Redirect = reject_redirect; // FreeRDP calls this before any second RDP dial.
    instance->VerifyX509Certificate = certificate;
    instance->PostConnect = post_connect;
    jclass verifier_class = (*env)->GetObjectClass(env, verifier);
    b->verify = verifier_class ? (*env)->GetMethodID(env, verifier_class, "accept", "([BLjava/lang/String;I)Z") : NULL;
    if (verifier_class) (*env)->DeleteLocalRef(env, verifier_class);
    if (!b->verify || (*env)->GetJavaVM(env, &b->vm) != JNI_OK) goto fail;
    b->verifier = (*env)->NewGlobalRef(env, verifier);
    b->command = CreateEvent(NULL, FALSE, FALSE, NULL);
    b->coverage = calloc((MAX_W * MAX_H + 63u) / 64u, sizeof(*b->coverage));
    if (!b->verifier || !b->command || !b->coverage) goto fail;
    rdpSettings *s = b->base.settings;
    if (!configure(s, port, w, h, private_directory) || !set_text(env, s, FreeRDP_ServerHostname, host) ||
        !set_text(env, s, FreeRDP_Username, user) || !set_text(env, s, FreeRDP_Domain, domain) ||
        !set_text(env, s, FreeRDP_Password, password)) goto fail;
    const char *endpoint = freerdp_settings_get_string(s, FreeRDP_ServerHostname);
    if (!endpoint || !*endpoint) goto fail;
    const size_t len = strlen(endpoint) + 1;
    b->endpoint = malloc(len);
    if (!b->endpoint) goto fail;
    memcpy(b->endpoint, endpoint, len);
    b->port = (UINT16)port;
    return (jlong)(uintptr_t)b;
fail:
    close_bridge(env, b);
    return 0;
}

JNIEXPORT jlong JNICALL JNI_RDP(nativeOpen)(JNIEnv *env, jclass cls, jstring host, jint port,
        jstring user, jstring domain, jstring password, jint w, jint h, jobject verifier, jstring directory) {
    (void)cls;
    if (!size_ok((uint32_t)w, (uint32_t)h) || port <= 0 || port > UINT16_MAX || !verifier || !directory) return 0;
    const char *private_directory = (*env)->GetStringUTFChars(env, directory, NULL);
    if (!private_directory) return 0;
    jlong handle = 0;
    if (evnc_rdp_home_init(private_directory))
        handle = open_bridge(env, host, port, user, domain, password, w, h, verifier, private_directory);
    (*env)->ReleaseStringUTFChars(env, directory, private_directory);
    return handle;
}

static enum rdp_connect_result classify_connect_error(UINT32 error) {
    switch (error) {
        case FREERDP_ERROR_DNS_ERROR:
        case FREERDP_ERROR_DNS_NAME_NOT_FOUND:
            return RDP_DNS_FAILED;
        case FREERDP_ERROR_CONNECT_FAILED: // The pinned direct path sets this in its TCP setup.
            return RDP_TCP_FAILED;
        case FREERDP_ERROR_TLS_CONNECT_FAILED:
            return RDP_TLS_FAILED;
        case FREERDP_ERROR_SECURITY_NEGO_CONNECT_FAILED: // FreeRDP also uses this for failed connections without a specific error.
            return RDP_NEGOTIATION_FAILED;
        case FREERDP_ERROR_CONNECT_HYBRID_REQUIRED_BY_SERVER:
            return RDP_NLA_UNAVAILABLE;
        case FREERDP_ERROR_CONNECT_LOGON_FAILURE:
        case FREERDP_ERROR_CONNECT_WRONG_PASSWORD:
            return RDP_AUTH_REJECTED;
        case FREERDP_ERROR_AUTHENTICATION_FAILED: // NLA can fail without any proof that the password was wrong.
        case FREERDP_ERROR_CONNECT_NO_OR_MISSING_CREDENTIALS:
        case FREERDP_ERROR_CONNECT_KDC_UNREACHABLE:
            return RDP_AUTHENTICATION_FAILED;
        case FREERDP_ERROR_INSUFFICIENT_PRIVILEGES:
        case FREERDP_ERROR_CONNECT_ACCESS_DENIED:
        case FREERDP_ERROR_CONNECT_ACCOUNT_RESTRICTION:
        case FREERDP_ERROR_CONNECT_ACCOUNT_DISABLED:
        case FREERDP_ERROR_CONNECT_ACCOUNT_LOCKED_OUT:
        case FREERDP_ERROR_CONNECT_ACCOUNT_EXPIRED:
        case FREERDP_ERROR_CONNECT_CLIENT_REVOKED:
        case FREERDP_ERROR_CONNECT_LOGON_TYPE_NOT_GRANTED:
        case FREERDP_ERROR_CONNECT_PASSWORD_EXPIRED:
        case FREERDP_ERROR_CONNECT_PASSWORD_CERTAINLY_EXPIRED:
        case FREERDP_ERROR_CONNECT_PASSWORD_MUST_CHANGE:
        case FREERDP_ERROR_CONNECT_NTLM_BLOCKED:
            return RDP_ACCOUNT_POLICY_DENIED;
        case FREERDP_ERROR_MCS_CONNECT_INITIAL_ERROR:
        case FREERDP_ERROR_POST_CONNECT_FAILED:
        case FREERDP_ERROR_CONNECT_ACTIVATION_TIMEOUT:
            return RDP_SESSION_INIT_FAILED;
        default: // A transport reset can happen at more than one stage; do not guess.
            return RDP_CONNECTION_FAILED;
    }
}

JNIEXPORT jint JNICALL JNI_RDP(nativeConnect)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    struct bridge *b = bridge(handle);
    if (!b || b->connected || atomic_load(&b->stopped)) return RDP_CONNECTION_FAILED;
    b->connected = freerdp_connect(b->base.instance);
    if (b->redirect_rejected) return RDP_REDIRECTION_REJECTED;
    if (b->connected) {
        RECTANGLE_16 rect = { 0, 0, (UINT16)(b->w - 1), (UINT16)(b->h - 1) };
        if (b->base.update->RefreshRect) b->base.update->RefreshRect(&b->base, 1, &rect);
        return RDP_CONNECTED;
    }
    if (b->rejected) return RDP_CERTIFICATE_REJECTED;
    if (b->post_connect_result != RDP_CONNECTED) return b->post_connect_result;
    return classify_connect_error(freerdp_get_last_error(&b->base));
}

JNIEXPORT jint JNICALL JNI_RDP(nativeAwait)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    struct bridge *b = bridge(handle);
    if (!b || !b->connected || atomic_load(&b->stopped)) return -1;
    HANDLE events[64];
    DWORD count = freerdp_get_event_handles(&b->base, events, 63);
    if (!count || count > 63) return -1;
    events[count] = b->command;
    DWORD ready = WaitForMultipleObjects(count + 1, events, FALSE, INFINITE);
    if (atomic_load(&b->stopped) || ready >= WAIT_OBJECT_0 + count + 1) return -1;
    if (ready == WAIT_OBJECT_0 + count) return 0;
    uint64_t before = b->serial;
    BOOL received = freerdp_check_event_handles(&b->base);
    if (b->redirect_rejected) return RDP_REDIRECTION_REJECTED;
    if (!received || freerdp_shall_disconnect_context(&b->base)) return -1;
    return b->serial != before && !b->missing ? 1 : 0;
}

JNIEXPORT jlong JNICALL JNI_RDP(nativeDescribe)(JNIEnv *env, jclass cls, jlong handle, jintArray size) {
    (void)cls;
    struct bridge *b = bridge(handle);
    if (!b || !b->connected || b->missing || !size || (*env)->GetArrayLength(env, size) != 2) return 0;
    const jint dimensions[2] = { (jint)b->w, (jint)b->h };
    (*env)->SetIntArrayRegion(env, size, 0, 2, dimensions);
    return (*env)->ExceptionCheck(env) ? 0 : (jlong)b->serial;
}

static uint8_t *direct_buffer(JNIEnv *env, jobject pixels, size_t bytes) {
    if (!pixels || (*env)->GetDirectBufferCapacity(env, pixels) < (jlong)bytes) return NULL;
    return (*env)->GetDirectBufferAddress(env, pixels);
}

JNIEXPORT jlong JNICALL JNI_RDP(nativeSnapshot)(JNIEnv *env, jclass cls, jlong handle,
        jobject pixels, jint w, jint h) {
    (void)cls;
    struct bridge *b = bridge(handle);
    if (!b || !b->connected || b->missing || b->w != (uint32_t)w || b->h != (uint32_t)h) return 0;
    rdpGdi *gdi = b->base.gdi;
    size_t row = b->w * 4u;
    uint8_t *dest = direct_buffer(env, pixels, row * b->h);
    if (!dest || !gdi || !gdi->primary_buffer || gdi->stride < row) return 0;
    for (uint32_t y = 0; y < b->h; ++y) {
        memcpy(dest + y * row, gdi->primary_buffer + (size_t)y * gdi->stride, row);
        for (size_t x = 3; x < row; x += 4) dest[y * row + x] = 255u;
    }
    return (jlong)b->serial;
}

JNIEXPORT jboolean JNICALL JNI_RDP(nativeInput)(JNIEnv *env, jclass cls, jlong handle,
        jint kind, jint code, jint x, jint y) {
    (void)env; (void)cls;
    struct bridge *b = bridge(handle);
    if (!b || !b->connected || b->missing || atomic_load(&b->stopped) || code < 0 || code > UINT16_MAX)
        return JNI_FALSE;
    rdpInput *input = b->base.input;
    switch (kind) {
        case 1:
            return x >= 0 && y >= 0 && (uint32_t)x < b->w && (uint32_t)y < b->h &&
                    freerdp_input_send_mouse_event(input, (UINT16)code, (UINT16)x, (UINT16)y);
        case 2:
            return freerdp_input_send_keyboard_event_ex(input, x != 0, y != 0, (UINT32)code);
        case 3:
            return freerdp_input_send_unicode_keyboard_event(input, x ? 0 : KBD_FLAGS_RELEASE, (UINT16)code);
        default:
            return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL JNI_RDP(nativeWake)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    struct bridge *b = bridge(handle);
    if (b) SetEvent(b->command);
}

JNIEXPORT void JNICALL JNI_RDP(nativeAbort)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    struct bridge *b = bridge(handle);
    if (b && !atomic_exchange(&b->stopped, true)) {
        SetEvent(b->command);
        freerdp_abort_connect_context(&b->base);
    }
}

JNIEXPORT void JNICALL JNI_RDP(nativeClose)(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    if (handle) close_bridge(env, bridge(handle));
}

JNIEXPORT jlong JNICALL JNI_RDP(nativeOpenWindow)(JNIEnv *env, jclass cls, jobject surface, jint w, jint h) {
    (void)cls;
    if (!surface || !size_ok((uint32_t)w, (uint32_t)h)) return 0;
    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!window) return 0;
    if (ANativeWindow_setBuffersGeometry(window, w, h, WINDOW_FORMAT_RGBA_8888) != 0) {
        ANativeWindow_release(window);
        return 0;
    }
    return (jlong)(uintptr_t)window;
}

JNIEXPORT jlong JNICALL JNI_RDP(nativePostWindow)(JNIEnv *env, jclass cls, jlong handle,
        jobject pixels, jint source_w, jint source_h, jint x, jint y, jint w, jint h) {
    (void)cls;
    ANativeWindow *window = (ANativeWindow *)(uintptr_t)handle;
    if (!window || !size_ok((uint32_t)source_w, (uint32_t)source_h) ||
        !size_ok((uint32_t)w, (uint32_t)h) || x < 0 || y < 0 || x > source_w - w || y > source_h - h)
        return -1;
    size_t source_stride = (size_t)source_w * 4;
    const uint8_t *src = direct_buffer(env, pixels, source_stride * (size_t)source_h);
    if (!src) return -1;
    ANativeWindow_Buffer frame;
    if (ANativeWindow_lock(window, &frame, NULL) != 0) return -1;
    bool valid = frame.bits && frame.stride >= frame.width && size_ok((uint32_t)frame.width, (uint32_t)frame.height) &&
                 frame.format == WINDOW_FORMAT_RGBA_8888 && frame.stride <= 4096;
    if (valid) {
        size_t pitch = (size_t)frame.stride * 4;
        for (int row = 0; row < frame.height; ++row) {
            uint8_t *out = (uint8_t *)frame.bits + pitch * (size_t)row;
            size_t written = row < h ? (size_t)(w < frame.width ? w : frame.width) * 4 : 0;
            if (written) memcpy(out, src + (size_t)(y + row) * source_stride + (size_t)x * 4, written);
            memset(out + written, 0, pitch - written);
        }
    }
    int result = ANativeWindow_unlockAndPost(window);
    return valid && frame.width == w && frame.height == h && result == 0 ? (jlong)w * h * 4 : -1;
}

JNIEXPORT void JNICALL JNI_RDP(nativeCloseWindow)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    if (handle) ANativeWindow_release((ANativeWindow *)(uintptr_t)handle);
}
