/* SPDX-License-Identifier: MIT */
#define VK_USE_PLATFORM_ANDROID_KHR
#include <android/native_window.h>
#include "live_wsi.h"
#include <stdbool.h>
static VkResult create_android(VkInstance instance, PFN_vkGetInstanceProcAddr get,
        void *window, VkSurfaceKHR *surface) {
    PFN_vkCreateAndroidSurfaceKHR create = (PFN_vkCreateAndroidSurfaceKHR)get(instance, "vkCreateAndroidSurfaceKHR");
    if (!create) return VK_ERROR_EXTENSION_NOT_PRESENT;
    const VkAndroidSurfaceCreateInfoKHR info = {.sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR,
        .window = window};
    return create(instance, &info, NULL, surface);
}
static void release_window(void *window) { ANativeWindow_release(window); }
/* Actual reusable Android owner; must be called only by exclusive worker.
 * No app JNI caller yet. Reference remains held until proven-safe close. */
enum evnc_vk_status evnc_vk_live_android_open(ANativeWindow *window,
        struct evnc_vk_live_wsi **owner, int32_t *vk_result) {
    if (!window || !owner || *owner || !vk_result) return EVNC_VK_INVALID_ARGUMENT;
    ANativeWindow_acquire(window);
    int32_t width = ANativeWindow_getWidth(window), height = ANativeWindow_getHeight(window);
    enum evnc_vk_status status = EVNC_VK_INVALID_ARGUMENT;
    if (width > 0 && height > 0)
        status = evnc_vk_live_open((uint32_t)width, (uint32_t)height, VK_KHR_ANDROID_SURFACE_EXTENSION_NAME,
            create_android, window, release_window, owner, vk_result);
    if (status != EVNC_VK_OK) ANativeWindow_release(window);
    return status;
}

/* Worker-only persistent textured owner. The caller retains budget context
 * until the owner proves safe retirement and invokes its release callback. */
enum evnc_vk_status evnc_vk_live_android_open_texture(ANativeWindow *window,
        uint32_t texture_width, uint32_t texture_height, uint64_t staging, bool compute,
        const struct evnc_vk_memory_owner *budget, struct evnc_vk_live_wsi **owner, int32_t *vk_result) {
    if (!window || !owner || *owner || !vk_result) return EVNC_VK_INVALID_ARGUMENT;
    ANativeWindow_acquire(window);
    int32_t width = ANativeWindow_getWidth(window), height = ANativeWindow_getHeight(window);
    enum evnc_vk_status status = EVNC_VK_INVALID_ARGUMENT;
    if (width > 0 && height > 0)
        status = evnc_vk_live_open_sized_texture(texture_width, texture_height,
            (uint32_t)width, (uint32_t)height, staging, compute,
            VK_KHR_ANDROID_SURFACE_EXTENSION_NAME, create_android, window, release_window,
            budget, owner, vk_result);
    if (status != EVNC_VK_OK) ANativeWindow_release(window);
    return status;
}

enum evnc_vk_status evnc_vk_live_android_open_direct(ANativeWindow *window, uint32_t width, uint32_t height,
        struct evnc_uvpp_arena *arena, struct evnc_vk_live_wsi **owner, int32_t *result) {
    if (!window || !arena || !owner || *owner) return EVNC_VK_INVALID_ARGUMENT;
    ANativeWindow_acquire(window);
    int32_t w = ANativeWindow_getWidth(window), h = ANativeWindow_getHeight(window);
    enum evnc_vk_status status = EVNC_VK_INVALID_ARGUMENT;
    if (w > 0 && h > 0) status = evnc_vk_live_open_direct(width, height, (uint32_t)w, (uint32_t)h,
            create_android, window, release_window, arena, owner, result);
    if (status != EVNC_VK_OK) ANativeWindow_release(window);
    return status;
}
