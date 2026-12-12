/* SPDX-License-Identifier: MIT */
#ifndef EVNC_GPU_LEASE_BRIDGE_H
#define EVNC_GPU_LEASE_BRIDGE_H
#include <stddef.h>
#include <stdint.h>
/* Versioned C ABI across CPU and Vulkan shared libraries. Synchronous,
 * tightly packed destination; no native pointer crosses Java or survives. */
typedef int64_t (*evnc_gpu_lease_copy_v1_fn)(uint64_t capture, uint64_t sequence,
    uint32_t x, uint32_t y, uint32_t width, uint32_t height, uint32_t *destination,
    size_t length, uint32_t format);
int64_t evnc_gpu_lease_copy_v1(uint64_t capture, uint64_t sequence,
    uint32_t x, uint32_t y, uint32_t width, uint32_t height, uint32_t *destination,
    size_t length, uint32_t format);
#endif
