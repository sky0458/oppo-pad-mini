/* SPDX-License-Identifier: MIT
 * Compile-only Android platform adapter for isolated WSI diagnostic.
 * No production JNI, APK linkage or app caller.
 */
#define VK_USE_PLATFORM_ANDROID_KHR
#include <android/native_window.h>
#include "wsi.h"

static VkResult create_android_surface(VkInstance instance, PFN_vkGetInstanceProcAddr get,
        void *platform, VkSurfaceKHR *surface) {
    PFN_vkCreateAndroidSurfaceKHR create =
        (PFN_vkCreateAndroidSurfaceKHR)get(instance, "vkCreateAndroidSurfaceKHR");
    if (!create) return VK_ERROR_EXTENSION_NOT_PRESENT;
    const VkAndroidSurfaceCreateInfoKHR info = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR, .window = platform
    };
    return create(instance, &info, NULL, surface);
}
enum evnc_vk_status evnc_vk_android_wsi_diagnostic(ANativeWindow *window,
        uint32_t frames, struct evnc_vk_wsi_report *report) {
    if (!window || !report) return EVNC_VK_INVALID_ARGUMENT;
    ANativeWindow_acquire(window);
    int32_t width = ANativeWindow_getWidth(window), height = ANativeWindow_getHeight(window);
    enum evnc_vk_status status = EVNC_VK_INVALID_ARGUMENT;
    if (width > 0 && height > 0)
        status = evnc_vk_wsi_diagnostic((uint32_t)width, (uint32_t)height, frames,
            VK_KHR_ANDROID_SURFACE_EXTENSION_NAME, create_android_surface, window, report);
    ANativeWindow_release(window);
    return status;
}
