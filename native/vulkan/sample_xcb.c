/* SPDX-License-Identifier: MIT */
#define VK_USE_PLATFORM_XCB_KHR
#include <xcb/xcb.h>
#include "sample.h"
#include <stdio.h>
#include <stdlib.h>
#include <inttypes.h>
struct window { xcb_connection_t *connection; xcb_window_t id; };
static VkResult create_xcb(VkInstance instance, PFN_vkGetInstanceProcAddr get,
        void *platform, VkSurfaceKHR *surface) {
    struct window *window = platform;
    PFN_vkCreateXcbSurfaceKHR create = (PFN_vkCreateXcbSurfaceKHR)get(instance, "vkCreateXcbSurfaceKHR");
    if (!create) return VK_ERROR_EXTENSION_NOT_PRESENT;
    const VkXcbSurfaceCreateInfoKHR info = {
        .sType = VK_STRUCTURE_TYPE_XCB_SURFACE_CREATE_INFO_KHR,
        .connection = window->connection, .window = window->id
    };
    return create(instance, &info, NULL, surface);
}
static void checked(xcb_connection_t *connection, xcb_void_cookie_t cookie) {
    xcb_generic_error_t *error = xcb_request_check(connection, cookie);
    if (error) {fprintf(stderr, "XCB error %u\n", error->error_code); free(error); exit(EXIT_FAILURE);}
}
int32_t evnc_vk_sample_xcb(uint32_t width, uint32_t height, uint64_t staging,
        evnc_vk_admit admit, void *context, int32_t *vk_result) {
    if (!vk_result || !width || !height || width > UINT16_MAX || height > UINT16_MAX)
        return EVNC_VK_INVALID_ARGUMENT;
    *vk_result = VK_SUCCESS;
    int screen_index = 0;
    xcb_connection_t *connection = xcb_connect(NULL, &screen_index);
    if (!connection || xcb_connection_has_error(connection)) {
        if (connection) xcb_disconnect(connection);
        return EVNC_VK_DRIVER_FAILURE;
    }
    xcb_screen_iterator_t iterator = xcb_setup_roots_iterator(xcb_get_setup(connection));
    for (int i = 0; i < screen_index && iterator.rem; ++i) xcb_screen_next(&iterator);
    if (!iterator.rem || !iterator.data) {xcb_disconnect(connection); return EVNC_VK_DRIVER_FAILURE;}
    struct window window = {connection, xcb_generate_id(connection)};
    checked(connection, xcb_create_window_checked(connection, XCB_COPY_FROM_PARENT, window.id,
        iterator.data->root, 0, 0, (uint16_t)width, (uint16_t)height, 0,
        XCB_WINDOW_CLASS_INPUT_OUTPUT, iterator.data->root_visual, 0, NULL));
    checked(connection, xcb_map_window_checked(connection, window.id));
    struct evnc_vk_surface_request surface = {
        .extension = VK_KHR_XCB_SURFACE_EXTENSION_NAME, .create = create_xcb, .platform = &window
    };
    struct evnc_vk_sample_report report = {0};
    int32_t status = evnc_vk_verify_surface(width, height, staging, admit, context,
        &surface, evnc_vk_sample_present, &report, vk_result);
    printf("sample %ux%u status=%d presented=%u retired=%u verified_pixels=%" PRIu64
           " system_logical_bytes=%" PRIu64 "\n", width, height, status,
        report.wsi.presented, report.wsi.retired, report.verified_pixels, report.wsi.logical_swapchain_bytes);
    fflush(stdout);
    checked(connection, xcb_destroy_window_checked(connection, window.id));
    xcb_disconnect(connection);
    if (status == EVNC_VK_OK && (report.wsi.presented != 8 || report.wsi.retired != 8
            || report.verified_pixels != (uint64_t)width * height * 8))
        return EVNC_VK_PIXEL_MISMATCH;
    return status;
}
