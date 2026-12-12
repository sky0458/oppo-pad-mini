/* SPDX-License-Identifier: MIT */
#ifndef EVNC_VULKAN_PATTERN_H
#define EVNC_VULKAN_PATTERN_H
#include <stdbool.h>
#include <stdint.h>
#include <vulkan/vulkan.h>
struct region { uint32_t x, y, w, h; };
static inline void pixel(uint32_t x, uint32_t y, bool updated, uint32_t format, uint8_t out[4]) {
    uint8_t red = (uint8_t)(x * 17u + y * 13u + (updated ? 91u : 0u));
    uint8_t green = (uint8_t)(x * 3u + y * 29u + (updated ? 47u : 0u));
    uint8_t blue = (uint8_t)(x * 11u + y * 7u + (updated ? 183u : 0u));
    bool bgra = format == VK_FORMAT_B8G8R8A8_UNORM;
    out[0] = bgra ? blue : red;
    out[1] = green;
    out[2] = bgra ? red : blue;
    out[3] = 255;
}
static inline bool contains(struct region area, uint32_t x, uint32_t y) {
    return x >= area.x && x - area.x < area.w && y >= area.y && y - area.y < area.h;
}
#endif
