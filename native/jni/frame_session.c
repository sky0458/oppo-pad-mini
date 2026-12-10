/* Packet-sized JNI bridge. No Java arrays pinned, no per-tile JNI, no retained Java pointers. */
#define _POSIX_C_SOURCE 200809L
#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <time.h>
#ifdef __ANDROID__
#include <android/bitmap.h>
#include <android/native_window_jni.h>
#endif

extern int64_t evnc_frame_required(uint32_t,uint32_t,uint32_t,uint32_t,uint32_t);
extern int64_t evnc_frame_create(uint64_t,uint64_t,uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,size_t,size_t,int32_t);
extern int64_t evnc_frame_resize(uint64_t,uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,size_t);
extern int64_t evnc_frame_required_mode(uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,int32_t);
extern int64_t evnc_frame_create_mode(uint64_t,uint64_t,uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,size_t,size_t,int32_t,int32_t);
extern int64_t evnc_frame_create_codec(uint64_t,uint64_t,uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,size_t,size_t,int32_t,int32_t,int32_t);
extern int64_t evnc_frame_codec_policy(uint64_t);
extern int64_t evnc_frame_store_stats(uint64_t,int64_t*,size_t);
extern int64_t evnc_frame_begin(uint64_t);
extern int64_t evnc_frame_packet(uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,const uint8_t*,size_t);
extern int64_t evnc_frame_mvs_stats(uint64_t,int64_t*,size_t);
extern int64_t evnc_frame_profile_enable(uint64_t,int32_t);
extern int64_t evnc_frame_profile_stats(uint64_t,int64_t*,size_t);
extern int64_t evnc_frame_raw(uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,const uint8_t*,size_t);
extern int64_t evnc_frame_copy(uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t,uint32_t);
extern int64_t evnc_frame_commit(uint64_t,int32_t);
extern int64_t evnc_frame_commit_auto(uint64_t);
extern int64_t evnc_frame_commit_auto_damage(uint64_t);
extern int64_t evnc_frame_abort(uint64_t);
extern int64_t evnc_frame_close(uint64_t);
extern int64_t evnc_frame_acquire(uint64_t,uint64_t);
extern int64_t evnc_frame_sequence(uint64_t);
extern int64_t evnc_frame_apply(uint64_t,uint32_t*,size_t,size_t,int32_t);
extern int64_t evnc_frame_finish(uint64_t,int32_t);
extern int64_t evnc_frame_surface_plan(uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,int32_t*);
extern int64_t evnc_frame_surface_apply(uint64_t,uint32_t,uint32_t,uint32_t,uint32_t,
        uint32_t,uint32_t,uint32_t,uint32_t,uint32_t*,size_t,size_t);

#define JNI_NAME(name) Java_io_github_externalvnc_repo_manager_rfb_codec_NativeFrameSession_##name
#define UNUSED (void)env; (void)type
#define BAD (-1)
JNIEXPORT jint JNICALL JNI_NAME(nativeFrameVersion)(JNIEnv *env,jclass type) {
    UNUSED;return 7;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeRequired)(JNIEnv *env,jclass type,jint w,jint h,jint tw,jint th,jint stride) {
    UNUSED;
    if(w<=0||h<=0||tw<=0||th<=0||stride<0)return BAD;
    return evnc_frame_required(w,h,tw,th,stride);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeCreate)(JNIEnv *env,jclass type,jlong session,jlong transport,jlong geometry,
        jint w,jint h,jint tw,jint th,jint stride,jlong pixel,jlong codec,jboolean optimized) {
    UNUSED;
    if(session<=0||transport<=0||geometry<=0||w<=0||h<=0||tw<=0||th<=0||stride<0
            ||pixel<=0||pixel>160LL*1024*1024||codec<=0||codec>64LL*1024*1024)return BAD;
    return evnc_frame_create(session,transport,geometry,w,h,tw,th,stride,(size_t)pixel,(size_t)codec,optimized);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeResize)(JNIEnv *env,jclass type,jlong id,jlong generation,
        jint w,jint h,jint tw,jint th,jint stride,jlong pixel) {
    UNUSED;
    if(id<=0||generation<=0||w<=0||h<=0||tw<=0||th<=0||stride<0||pixel<=0||pixel>160LL*1024*1024)return BAD;
    return evnc_frame_resize(id,generation,w,h,tw,th,stride,(size_t)pixel);
}
JNIEXPORT jboolean JNICALL JNI_NAME(nativeMvsStats)(JNIEnv *env,jclass type,jlong id,jlongArray target) {
    (void)type;
    if(!target||(*env)->GetArrayLength(env,target)!=32)return JNI_FALSE;
    int64_t values[32];
    if(evnc_frame_mvs_stats(id,values,32)!=0)return JNI_FALSE;
    jlong copy[32];
    for(size_t i=0;i<32;i++)copy[i]=(jlong)values[i];
    (*env)->SetLongArrayRegion(env,target,0,32,copy);
    return (*env)->ExceptionCheck(env)?JNI_FALSE:JNI_TRUE;
}
JNIEXPORT jboolean JNICALL JNI_NAME(nativeProfileEnable)(JNIEnv *env,jclass type,jlong id,jboolean enabled) {
    UNUSED;
    return evnc_frame_profile_enable(id,enabled)!=0?JNI_FALSE:JNI_TRUE;
}
JNIEXPORT jboolean JNICALL JNI_NAME(nativeProfileStats)(JNIEnv *env,jclass type,jlong id,jlongArray target) {
    (void)type;
    if(!target||(*env)->GetArrayLength(env,target)!=40)return JNI_FALSE;
    int64_t values[40];
    if(evnc_frame_profile_stats(id,values,40)!=0)return JNI_FALSE;
    jlong copy[40];
    for(size_t i=0;i<40;i++)copy[i]=(jlong)values[i];
    (*env)->SetLongArrayRegion(env,target,0,40,copy);
    return (*env)->ExceptionCheck(env)?JNI_FALSE:JNI_TRUE;
}
/* Independent timing capability, leaving frame ABI 7 and Store v1 intact. */
JNIEXPORT jint JNICALL JNI_NAME(nativeTimingVersion)(JNIEnv *env,jclass type) {
    UNUSED;return 1;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeThreadCpuNanos)(JNIEnv *env,jclass type) {
    UNUSED;
    struct timespec t;
    if(clock_gettime(CLOCK_THREAD_CPUTIME_ID,&t)!=0)return BAD;
    return (jlong)t.tv_sec*1000000000LL+t.tv_nsec;
}
JNIEXPORT jint JNICALL JNI_NAME(nativeCodecVersion)(JNIEnv *env,jclass type) {
    UNUSED;return 2;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeCreateCodec)(JNIEnv *env,jclass type,jlong session,jlong transport,jlong geometry,
        jint w,jint h,jint tw,jint th,jint stride,jlong pixel,jlong codec,jboolean incremental,jint policy) {
    UNUSED;
    if(session<=0||transport<=0||geometry<=0||w<=0||h<=0||tw<=0||th<=0||stride<0
            ||pixel<=0||pixel>160LL*1024*1024||codec<=0||codec>64LL*1024*1024||policy<0||policy>2)return BAD;
    return evnc_frame_create_codec(session,transport,geometry,w,h,tw,th,stride,(size_t)pixel,(size_t)codec,1,incremental,policy);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeCodecPolicy)(JNIEnv *env,jclass type,jlong id) {
    UNUSED;return evnc_frame_codec_policy(id);
}
JNIEXPORT jint JNICALL JNI_NAME(nativeStoreVersion)(JNIEnv *env,jclass type) {
    UNUSED;return 1;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeRequiredMode)(JNIEnv *env,jclass type,jint w,jint h,jint tw,jint th,jint stride) {
    UNUSED;
    if(w<=0||h<=0||tw<=0||th<=0||stride<0)return BAD;
    return evnc_frame_required_mode(w,h,tw,th,stride,1);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeCreateMode)(JNIEnv *env,jclass type,jlong session,jlong transport,jlong geometry,
        jint w,jint h,jint tw,jint th,jint stride,jlong pixel,jlong codec) {
    UNUSED;
    if(session<=0||transport<=0||geometry<=0||w<=0||h<=0||tw<=0||th<=0||stride<0
            ||pixel<=0||pixel>160LL*1024*1024||codec<=0||codec>64LL*1024*1024)return BAD;
    return evnc_frame_create_mode(session,transport,geometry,w,h,tw,th,stride,(size_t)pixel,(size_t)codec,1,1);
}
JNIEXPORT jboolean JNICALL JNI_NAME(nativeStoreStats)(JNIEnv *env,jclass type,jlong id,jlongArray target) {
    (void)type;
    if(!target||(*env)->GetArrayLength(env,target)!=16)return JNI_FALSE;
    int64_t values[16];
    if(evnc_frame_store_stats(id,values,16)!=0)return JNI_FALSE;
    jlong copy[16];
    for(size_t i=0;i<16;i++)copy[i]=(jlong)values[i];
    (*env)->SetLongArrayRegion(env,target,0,16,copy);
    return (*env)->ExceptionCheck(env)?JNI_FALSE:JNI_TRUE;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeBegin)(JNIEnv *env,jclass type,jlong id) {
    UNUSED; return evnc_frame_begin(id);
}
static void *direct(JNIEnv *env,jobject buffer,jint bytes) {
    if(!buffer||bytes<=0||(*env)->GetDirectBufferCapacity(env,buffer)<bytes)return NULL;
    return (*env)->GetDirectBufferAddress(env,buffer);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativePacket)(JNIEnv *env,jclass type,jlong id,jint x,jint y,jint w,jint h,jobject buffer,jint bytes) {
    (void)type;
    if(x<0||y<0||w<0||h<0)return BAD;
    const uint8_t *p=direct(env,buffer,bytes);
    return p?evnc_frame_packet(id,x,y,w,h,p,(size_t)bytes):BAD;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeRaw)(JNIEnv *env,jclass type,jlong id,jint x,jint y,jint w,jint h,
        jint format,jobject buffer,jint bytes) {
    (void)type;
    if(x<0||y<0||w<=0||h<=0)return BAD;
    const uint8_t *p=direct(env,buffer,bytes);
    return p?evnc_frame_raw(id,x,y,w,h,format,p,(size_t)bytes):BAD;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeCopy)(JNIEnv *env,jclass type,jlong id,jint sx,jint sy,jint x,jint y,jint w,jint h) {
    UNUSED;
    if(sx<0||sy<0||x<0||y<0||w<=0||h<=0)return BAD;
    return evnc_frame_copy(id,sx,sy,x,y,w,h);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeCommit)(JNIEnv *env,jclass type,jlong id,jboolean complete) {
    UNUSED;return evnc_frame_commit(id,complete);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeCommitAuto)(JNIEnv *env,jclass type,jlong id) {
    UNUSED;return evnc_frame_commit_auto(id);
}
/* The optional extension lives in NativeFrameSession$DamageCommit.
 * JNI encodes the nested-class '
JNIEXPORT jlong JNICALL JNI_NAME(nativeAbort)(JNIEnv *env,jclass type,jlong id) {
    UNUSED;return evnc_frame_abort(id);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeClose)(JNIEnv *env,jclass type,jlong id) {
    UNUSED;return evnc_frame_close(id);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeAcquire)(JNIEnv *env,jclass type,jlong id,jlong output) {
    UNUSED;return output>0?evnc_frame_acquire(id,output):BAD;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeSequence)(JNIEnv *env,jclass type,jlong id) {
    UNUSED;return evnc_frame_sequence(id);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeApply)(JNIEnv *env,jclass type,jlong id,jobject buffer,jint stride) {
    (void)type;
    if(!buffer||stride<=0)return BAD;
    jlong n=(*env)->GetDirectBufferCapacity(env,buffer);
    if(n<=0||n>160LL*1024*1024)return BAD;
    void *p=(*env)->GetDirectBufferAddress(env,buffer);
    return p?evnc_frame_apply(id,p,(size_t)n,(size_t)stride,0):BAD;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeApplyBitmap)(JNIEnv *env,jclass type,jlong id,jobject bitmap,jint width,jint height) {
    (void)type;
#ifdef __ANDROID__
    AndroidBitmapInfo info;
    if(!bitmap||width<=0||height<=0)return BAD;
    jclass bitmap_class=(*env)->FindClass(env,"android/graphics/Bitmap");
    if(!bitmap_class||!(*env)->IsInstanceOf(env,bitmap,bitmap_class))return BAD;
    jmethodID mutable=(*env)->GetMethodID(env,bitmap_class,"isMutable","()Z");
    if(!mutable)return BAD;
    jboolean writable=(*env)->CallBooleanMethod(env,bitmap,mutable);
    if((*env)->ExceptionCheck(env)||!writable)return BAD;
    if(AndroidBitmap_getInfo(env,bitmap,&info)!=ANDROID_BITMAP_RESULT_SUCCESS
            ||info.format!=ANDROID_BITMAP_FORMAT_RGBA_8888||info.width!=(uint32_t)width||info.height!=(uint32_t)height
            ||(uint64_t)info.stride*info.height>160ULL*1024*1024)return BAD;
    void *p=NULL;
    if(AndroidBitmap_lockPixels(env,bitmap,&p)!=ANDROID_BITMAP_RESULT_SUCCESS)return BAD;
    jlong result=evnc_frame_apply(id,p,(size_t)info.stride*info.height,info.stride,1);
    if(AndroidBitmap_unlockPixels(env,bitmap)!=ANDROID_BITMAP_RESULT_SUCCESS)return BAD;
    return result;
#else
    (void)env;(void)id;(void)bitmap;(void)width;(void)height;
    return BAD;
#endif
}
/* ABI 5: one reused Java array per native owner. No per-frame Java allocation.
 * Stage order: plan, window acquire/validation, lock, copy, post, requested
 * bounding area, expanded bounding area. Negative means not measured. */
#define SURFACE_STAGE_COUNT 7
#ifdef __ANDROID__
static int64_t monotonic_ns(void) {
    struct timespec t;
    if(clock_gettime(CLOCK_MONOTONIC,&t)!=0)return -1;
    return (int64_t)t.tv_sec*1000000000LL+t.tv_nsec;
}
static jlong elapsed_ns(int64_t start) {
    int64_t end=monotonic_ns();
    return start<0||end<start?-1:end-start;
}
static ANativeWindow *open_window(JNIEnv *env,jobject surface,jint w,jint h) {
    if(!surface||w<=0||h<=0)return NULL;
    jclass surface_class=(*env)->FindClass(env,"android/view/Surface");
    if(!surface_class)return NULL;
    jboolean valid=(*env)->IsInstanceOf(env,surface,surface_class);
    (*env)->DeleteLocalRef(env,surface_class);
    if(!valid)return NULL;
    ANativeWindow *window=ANativeWindow_fromSurface(env,surface);
    if(!window)return NULL;
    if(ANativeWindow_getWidth(window)!=w||ANativeWindow_getHeight(window)!=h){
        ANativeWindow_release(window);return NULL;
    }
    return window;
}
static int64_t plan_surface(jlong id,jint x,jint y,jint w,jint h,int32_t *requested,jlong *stages) {
    if(id<=0||x<0||y<0||w<=0||h<=0)return BAD;
    int64_t start=monotonic_ns();
    int64_t plan=evnc_frame_surface_plan(id,x,y,w,h,requested);
    stages[0]=elapsed_ns(start);
    if(plan>=0)stages[5]=(jlong)(requested[2]-requested[0])*(requested[3]-requested[1]);
    return plan;
}
static jlong post_window(ANativeWindow *window,jlong id,jint x,jint y,jint w,jint h,
        const int32_t *requested,jlong *stages) {
    int64_t start;
    ARect dirty={requested[0],requested[1],requested[2],requested[3]};
    ANativeWindow_Buffer buffer;
    start=monotonic_ns();
    if(ANativeWindow_lock(window,&buffer,&dirty)!=0)return BAD;
    stages[2]=elapsed_ns(start);
    int64_t result=BAD;
    uint64_t bytes=0;
    if(buffer.width==w&&buffer.height==h&&buffer.stride>=w&&buffer.bits
            &&(buffer.format==WINDOW_FORMAT_RGBA_8888||buffer.format==WINDOW_FORMAT_RGBX_8888)
            &&dirty.left>=0&&dirty.top>=0&&dirty.right<=w&&dirty.bottom<=h
            &&dirty.right>dirty.left&&dirty.bottom>dirty.top){
        stages[6]=(jlong)(dirty.right-dirty.left)*(dirty.bottom-dirty.top);
        bytes=(uint64_t)buffer.stride*4*(uint64_t)buffer.height;
        if(bytes<=72ULL*1024*1024){
            start=monotonic_ns();
            result=evnc_frame_surface_apply(id,x,y,w,h,dirty.left,dirty.top,dirty.right,dirty.bottom,
                    buffer.bits,(size_t)bytes,(size_t)buffer.stride*4);
            stages[3]=elapsed_ns(start);
        }
    }
    start=monotonic_ns();
    int posted=ANativeWindow_unlockAndPost(window);
    stages[4]=elapsed_ns(start);
    if(result<0||posted!=0)return BAD;
    return (jlong)((bytes<<32)|(uint64_t)result);
}
static jlong apply_surface(JNIEnv *env,jlong id,jobject surface,
        jint x,jint y,jint w,jint h,jlong *stages) {
    if(!surface)return BAD;
    int32_t requested[4];
    int64_t plan=plan_surface(id,x,y,w,h,requested,stages);
    if(plan<0)return BAD;
    if(plan==0)return evnc_frame_surface_apply(id,x,y,w,h,0,0,0,0,NULL,0,0);
    int64_t start=monotonic_ns();
    ANativeWindow *window=open_window(env,surface,w,h);
    if(!window)return BAD;
    stages[1]=elapsed_ns(start);
    jlong result=post_window(window,id,x,y,w,h,requested,stages);
    ANativeWindow_release(window);
    return result;
}
static jlong apply_window(ANativeWindow *window,jlong id,jint x,jint y,jint w,jint h,jlong *stages) {
    if(!window)return BAD;
    int32_t requested[4];
    int64_t plan=plan_surface(id,x,y,w,h,requested,stages);
    if(plan<0)return BAD;
    if(plan==0)return evnc_frame_surface_apply(id,x,y,w,h,0,0,0,0,NULL,0,0);
    stages[1]=0; /* No acquisition/geometry JNI on a live cached reference. */
    return post_window(window,id,x,y,w,h,requested,stages);
}
#endif
JNIEXPORT jlong JNICALL JNI_NAME(nativeApplySurface)(JNIEnv *env,jclass type,jlong id,jobject surface,
        jint x,jint y,jint w,jint h,jlongArray stage_array) {
    (void)type;
    if(!stage_array||(*env)->GetArrayLength(env,stage_array)!=SURFACE_STAGE_COUNT)return BAD;
    jlong stages[SURFACE_STAGE_COUNT]={-1,-1,-1,-1,-1,-1,-1};
#ifdef __ANDROID__
    jlong result=apply_surface(env,id,surface,x,y,w,h,stages);
#else
    (void)id;(void)surface;(void)x;(void)y;(void)w;(void)h;
    jlong result=BAD;
#endif
    if((*env)->ExceptionCheck(env))return BAD;
    (*env)->SetLongArrayRegion(env,stage_array,0,SURFACE_STAGE_COUNT,stages);
    return result;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeOpenWindow)(JNIEnv *env,jclass type,jobject surface,jint w,jint h) {
    (void)type;
#ifdef __ANDROID__
    return (jlong)(intptr_t)open_window(env,surface,w,h);
#else
    (void)env;(void)surface;(void)w;(void)h;return 0;
#endif
}
JNIEXPORT void JNICALL JNI_NAME(nativeCloseWindow)(JNIEnv *env,jclass type,jlong window) {
    UNUSED;
#ifdef __ANDROID__
    if(window)ANativeWindow_release((ANativeWindow *)(intptr_t)window);
#else
    (void)window;
#endif
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeApplyWindow)(JNIEnv *env,jclass type,jlong id,jlong window,
        jint x,jint y,jint w,jint h,jlongArray stage_array) {
    (void)type;
    if(!stage_array||(*env)->GetArrayLength(env,stage_array)!=SURFACE_STAGE_COUNT)return BAD;
    jlong stages[SURFACE_STAGE_COUNT]={-1,-1,-1,-1,-1,-1,-1};
#ifdef __ANDROID__
    jlong result=apply_window((ANativeWindow *)(intptr_t)window,id,x,y,w,h,stages);
#else
    (void)id;(void)window;(void)x;(void)y;(void)w;(void)h;
    jlong result=BAD;
#endif
    if((*env)->ExceptionCheck(env))return BAD;
    (*env)->SetLongArrayRegion(env,stage_array,0,SURFACE_STAGE_COUNT,stages);
    return result;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeFinish)(JNIEnv *env,jclass type,jlong id,jboolean applied) {
    UNUSED;return evnc_frame_finish(id,applied);
}

/* Private, reader-owned packet memory. Allocated only after transport admission.
 * The Java owner frees it before releasing the transport reservation. */
JNIEXPORT jobject JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativeWireMemory_nativeAllocate(
        JNIEnv *env,jclass type,jint bytes) {
    (void)type;
    if(bytes<256*1024||bytes>16*1024*1024)return NULL;
    void *p=malloc((size_t)bytes);
    if(!p)return NULL;
    jobject buffer=(*env)->NewDirectByteBuffer(env,p,bytes);
    if(!buffer)free(p);
    return buffer;
}
JNIEXPORT void JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativeWireMemory_nativeFree(
        JNIEnv *env,jclass type,jobject buffer) {
    (void)type;
    if(buffer)free((*env)->GetDirectBufferAddress(env,buffer));
}
 as '_00024'. */
JNIEXPORT jint JNICALL JNI_NAME(00024DamageCommit_nativeDamageVersion)(JNIEnv *env,jclass type) {
    UNUSED;return 1;
}
JNIEXPORT jlong JNICALL JNI_NAME(00024DamageCommit_nativeCommitAutoDamage)(JNIEnv *env,jclass type,jlong id) {
    UNUSED;return evnc_frame_commit_auto_damage(id);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeAbort)(JNIEnv *env,jclass type,jlong id) {
    UNUSED;return evnc_frame_abort(id);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeClose)(JNIEnv *env,jclass type,jlong id) {
    UNUSED;return evnc_frame_close(id);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeAcquire)(JNIEnv *env,jclass type,jlong id,jlong output) {
    UNUSED;return output>0?evnc_frame_acquire(id,output):BAD;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeSequence)(JNIEnv *env,jclass type,jlong id) {
    UNUSED;return evnc_frame_sequence(id);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeApply)(JNIEnv *env,jclass type,jlong id,jobject buffer,jint stride) {
    (void)type;
    if(!buffer||stride<=0)return BAD;
    jlong n=(*env)->GetDirectBufferCapacity(env,buffer);
    if(n<=0||n>160LL*1024*1024)return BAD;
    void *p=(*env)->GetDirectBufferAddress(env,buffer);
    return p?evnc_frame_apply(id,p,(size_t)n,(size_t)stride,0):BAD;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeApplyBitmap)(JNIEnv *env,jclass type,jlong id,jobject bitmap,jint width,jint height) {
    (void)type;
#ifdef __ANDROID__
    AndroidBitmapInfo info;
    if(!bitmap||width<=0||height<=0)return BAD;
    jclass bitmap_class=(*env)->FindClass(env,"android/graphics/Bitmap");
    if(!bitmap_class||!(*env)->IsInstanceOf(env,bitmap,bitmap_class))return BAD;
    jmethodID mutable=(*env)->GetMethodID(env,bitmap_class,"isMutable","()Z");
    if(!mutable)return BAD;
    jboolean writable=(*env)->CallBooleanMethod(env,bitmap,mutable);
    if((*env)->ExceptionCheck(env)||!writable)return BAD;
    if(AndroidBitmap_getInfo(env,bitmap,&info)!=ANDROID_BITMAP_RESULT_SUCCESS
            ||info.format!=ANDROID_BITMAP_FORMAT_RGBA_8888||info.width!=(uint32_t)width||info.height!=(uint32_t)height
            ||(uint64_t)info.stride*info.height>160ULL*1024*1024)return BAD;
    void *p=NULL;
    if(AndroidBitmap_lockPixels(env,bitmap,&p)!=ANDROID_BITMAP_RESULT_SUCCESS)return BAD;
    jlong result=evnc_frame_apply(id,p,(size_t)info.stride*info.height,info.stride,1);
    if(AndroidBitmap_unlockPixels(env,bitmap)!=ANDROID_BITMAP_RESULT_SUCCESS)return BAD;
    return result;
#else
    (void)env;(void)id;(void)bitmap;(void)width;(void)height;
    return BAD;
#endif
}
/* ABI 5: one reused Java array per native owner. No per-frame Java allocation.
 * Stage order: plan, window acquire/validation, lock, copy, post, requested
 * bounding area, expanded bounding area. Negative means not measured. */
#define SURFACE_STAGE_COUNT 7
#ifdef __ANDROID__
static int64_t monotonic_ns(void) {
    struct timespec t;
    if(clock_gettime(CLOCK_MONOTONIC,&t)!=0)return -1;
    return (int64_t)t.tv_sec*1000000000LL+t.tv_nsec;
}
static jlong elapsed_ns(int64_t start) {
    int64_t end=monotonic_ns();
    return start<0||end<start?-1:end-start;
}
static ANativeWindow *open_window(JNIEnv *env,jobject surface,jint w,jint h) {
    if(!surface||w<=0||h<=0)return NULL;
    jclass surface_class=(*env)->FindClass(env,"android/view/Surface");
    if(!surface_class)return NULL;
    jboolean valid=(*env)->IsInstanceOf(env,surface,surface_class);
    (*env)->DeleteLocalRef(env,surface_class);
    if(!valid)return NULL;
    ANativeWindow *window=ANativeWindow_fromSurface(env,surface);
    if(!window)return NULL;
    if(ANativeWindow_getWidth(window)!=w||ANativeWindow_getHeight(window)!=h){
        ANativeWindow_release(window);return NULL;
    }
    return window;
}
static int64_t plan_surface(jlong id,jint x,jint y,jint w,jint h,int32_t *requested,jlong *stages) {
    if(id<=0||x<0||y<0||w<=0||h<=0)return BAD;
    int64_t start=monotonic_ns();
    int64_t plan=evnc_frame_surface_plan(id,x,y,w,h,requested);
    stages[0]=elapsed_ns(start);
    if(plan>=0)stages[5]=(jlong)(requested[2]-requested[0])*(requested[3]-requested[1]);
    return plan;
}
static jlong post_window(ANativeWindow *window,jlong id,jint x,jint y,jint w,jint h,
        const int32_t *requested,jlong *stages) {
    int64_t start;
    ARect dirty={requested[0],requested[1],requested[2],requested[3]};
    ANativeWindow_Buffer buffer;
    start=monotonic_ns();
    if(ANativeWindow_lock(window,&buffer,&dirty)!=0)return BAD;
    stages[2]=elapsed_ns(start);
    int64_t result=BAD;
    uint64_t bytes=0;
    if(buffer.width==w&&buffer.height==h&&buffer.stride>=w&&buffer.bits
            &&(buffer.format==WINDOW_FORMAT_RGBA_8888||buffer.format==WINDOW_FORMAT_RGBX_8888)
            &&dirty.left>=0&&dirty.top>=0&&dirty.right<=w&&dirty.bottom<=h
            &&dirty.right>dirty.left&&dirty.bottom>dirty.top){
        stages[6]=(jlong)(dirty.right-dirty.left)*(dirty.bottom-dirty.top);
        bytes=(uint64_t)buffer.stride*4*(uint64_t)buffer.height;
        if(bytes<=72ULL*1024*1024){
            start=monotonic_ns();
            result=evnc_frame_surface_apply(id,x,y,w,h,dirty.left,dirty.top,dirty.right,dirty.bottom,
                    buffer.bits,(size_t)bytes,(size_t)buffer.stride*4);
            stages[3]=elapsed_ns(start);
        }
    }
    start=monotonic_ns();
    int posted=ANativeWindow_unlockAndPost(window);
    stages[4]=elapsed_ns(start);
    if(result<0||posted!=0)return BAD;
    return (jlong)((bytes<<32)|(uint64_t)result);
}
static jlong apply_surface(JNIEnv *env,jlong id,jobject surface,
        jint x,jint y,jint w,jint h,jlong *stages) {
    if(!surface)return BAD;
    int32_t requested[4];
    int64_t plan=plan_surface(id,x,y,w,h,requested,stages);
    if(plan<0)return BAD;
    if(plan==0)return evnc_frame_surface_apply(id,x,y,w,h,0,0,0,0,NULL,0,0);
    int64_t start=monotonic_ns();
    ANativeWindow *window=open_window(env,surface,w,h);
    if(!window)return BAD;
    stages[1]=elapsed_ns(start);
    jlong result=post_window(window,id,x,y,w,h,requested,stages);
    ANativeWindow_release(window);
    return result;
}
static jlong apply_window(ANativeWindow *window,jlong id,jint x,jint y,jint w,jint h,jlong *stages) {
    if(!window)return BAD;
    int32_t requested[4];
    int64_t plan=plan_surface(id,x,y,w,h,requested,stages);
    if(plan<0)return BAD;
    if(plan==0)return evnc_frame_surface_apply(id,x,y,w,h,0,0,0,0,NULL,0,0);
    stages[1]=0; /* No acquisition/geometry JNI on a live cached reference. */
    return post_window(window,id,x,y,w,h,requested,stages);
}
#endif
JNIEXPORT jlong JNICALL JNI_NAME(nativeApplySurface)(JNIEnv *env,jclass type,jlong id,jobject surface,
        jint x,jint y,jint w,jint h,jlongArray stage_array) {
    (void)type;
    if(!stage_array||(*env)->GetArrayLength(env,stage_array)!=SURFACE_STAGE_COUNT)return BAD;
    jlong stages[SURFACE_STAGE_COUNT]={-1,-1,-1,-1,-1,-1,-1};
#ifdef __ANDROID__
    jlong result=apply_surface(env,id,surface,x,y,w,h,stages);
#else
    (void)id;(void)surface;(void)x;(void)y;(void)w;(void)h;
    jlong result=BAD;
#endif
    if((*env)->ExceptionCheck(env))return BAD;
    (*env)->SetLongArrayRegion(env,stage_array,0,SURFACE_STAGE_COUNT,stages);
    return result;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeOpenWindow)(JNIEnv *env,jclass type,jobject surface,jint w,jint h) {
    (void)type;
#ifdef __ANDROID__
    return (jlong)(intptr_t)open_window(env,surface,w,h);
#else
    (void)env;(void)surface;(void)w;(void)h;return 0;
#endif
}
JNIEXPORT void JNICALL JNI_NAME(nativeCloseWindow)(JNIEnv *env,jclass type,jlong window) {
    UNUSED;
#ifdef __ANDROID__
    if(window)ANativeWindow_release((ANativeWindow *)(intptr_t)window);
#else
    (void)window;
#endif
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeApplyWindow)(JNIEnv *env,jclass type,jlong id,jlong window,
        jint x,jint y,jint w,jint h,jlongArray stage_array) {
    (void)type;
    if(!stage_array||(*env)->GetArrayLength(env,stage_array)!=SURFACE_STAGE_COUNT)return BAD;
    jlong stages[SURFACE_STAGE_COUNT]={-1,-1,-1,-1,-1,-1,-1};
#ifdef __ANDROID__
    jlong result=apply_window((ANativeWindow *)(intptr_t)window,id,x,y,w,h,stages);
#else
    (void)id;(void)window;(void)x;(void)y;(void)w;(void)h;
    jlong result=BAD;
#endif
    if((*env)->ExceptionCheck(env))return BAD;
    (*env)->SetLongArrayRegion(env,stage_array,0,SURFACE_STAGE_COUNT,stages);
    return result;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeFinish)(JNIEnv *env,jclass type,jlong id,jboolean applied) {
    UNUSED;return evnc_frame_finish(id,applied);
}

/* Private, reader-owned packet memory. Allocated only after transport admission.
 * The Java owner frees it before releasing the transport reservation. */
JNIEXPORT jobject JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativeWireMemory_nativeAllocate(
        JNIEnv *env,jclass type,jint bytes) {
    (void)type;
    if(bytes<256*1024||bytes>16*1024*1024)return NULL;
    void *p=malloc((size_t)bytes);
    if(!p)return NULL;
    jobject buffer=(*env)->NewDirectByteBuffer(env,p,bytes);
    if(!buffer)free(p);
    return buffer;
}
JNIEXPORT void JNICALL
Java_io_github_externalvnc_repo_manager_rfb_codec_NativeWireMemory_nativeFree(
        JNIEnv *env,jclass type,jobject buffer) {
    (void)type;
    if(buffer)free((*env)->GetDirectBufferAddress(env,buffer));
}
