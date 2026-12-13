/* SPDX-License-Identifier: MIT */
#define VK_USE_PLATFORM_XCB_KHR
#include <xcb/xcb.h>
#include "wsi.h"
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
static void require(int condition, const char *message) {
    if (!condition) { fprintf(stderr, "FAIL %s\n", message); exit(EXIT_FAILURE); }
}
static void checked(xcb_connection_t *connection, xcb_void_cookie_t cookie) {
    xcb_generic_error_t *error = xcb_request_check(connection, cookie);
    if (error) { fprintf(stderr, "XCB error %u\n", error->error_code); free(error); exit(EXIT_FAILURE); }
}
static void test(xcb_connection_t *connection, xcb_screen_t *screen, uint16_t w, uint16_t h) {
    struct window window = {connection, xcb_generate_id(connection)};
    checked(connection, xcb_create_window_checked(connection, XCB_COPY_FROM_PARENT, window.id,
        screen->root, 0, 0, w, h, 0, XCB_WINDOW_CLASS_INPUT_OUTPUT, screen->root_visual, 0, NULL));
    checked(connection, xcb_map_window_checked(connection, window.id));
    xcb_get_geometry_reply_t *geometry = xcb_get_geometry_reply(connection, xcb_get_geometry(connection, window.id), NULL);
    require(geometry && geometry->width == w && geometry->height == h, "window geometry");
    free(geometry);
    struct evnc_vk_wsi_report report;
    enum evnc_vk_status status = evnc_vk_wsi_diagnostic(w, h, 16,
        VK_KHR_XCB_SURFACE_EXTENSION_NAME, create_xcb, &window, &report);
    printf("wsi %ux%u status=%d vk_result=%d images=%u format=%u presented=%u retired=%u reacquired=%u logical_bytes=%" PRIu64 "\n",
        w, h, status, report.vk_result, report.image_count, report.format,
        report.presented, report.retired, report.reacquired, report.logical_swapchain_bytes);
    fflush(stdout);
    require(status == EVNC_VK_OK, "actual XCB swapchain and present fences");
    require(report.presented == 16 && report.retired == 16, "all presents explicitly retired");
    require(report.image_count >= 1 && report.image_count <= 8 && report.reacquired > 0, "bounded image reuse");
    require(report.logical_swapchain_bytes == (uint64_t)w * h * 4 * report.image_count, "logical bytes");
    checked(connection, xcb_destroy_window_checked(connection, window.id));
}
int main(void) {
    int screen_index = 0;
    xcb_connection_t *connection = xcb_connect(NULL, &screen_index);
    require(connection && !xcb_connection_has_error(connection), "connect Xvfb");
    xcb_screen_iterator_t iterator = xcb_setup_roots_iterator(xcb_get_setup(connection));
    for (int i = 0; i < screen_index && iterator.rem; ++i) xcb_screen_next(&iterator);
    require(iterator.rem && iterator.data, "XCB screen");
    struct evnc_vk_wsi_report report;
    require(evnc_vk_wsi_diagnostic(637, 371, 0, NULL, NULL, NULL, &report) == EVNC_VK_INVALID_ARGUMENT,
        "reject empty frame sequence");
    test(connection, iterator.data, 637, 371);
    test(connection, iterator.data, 1280, 720);
    test(connection, iterator.data, 637, 371);
    xcb_disconnect(connection);
    puts("PASS real XCB swapchain presentation and explicit WSI retirement");
    return EXIT_SUCCESS;
}
