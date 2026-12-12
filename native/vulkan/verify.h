/* SPDX-License-Identifier: MIT */
#ifndef EVNC_VULKAN_VERIFY_H
#define EVNC_VULKAN_VERIFY_H
#include <stdint.h>

/* Diagnostic executable only; no production caller.
 * The owner retains both reservation tickets until this function returns.
 * Admission must precede every VkDeviceMemory allocation. */
typedef int32_t (*evnc_vk_admit)(void *context, uint64_t image_bytes, uint64_t staging_bytes);

/* Returns evnc_vk_status, with vk_result set on all paths.
 * fail_after=0 runs the oracle; 1..9 inject failure after admission,
 * image allocation/bind, staging allocation/bind/map, pool, fence,
 * or first completed GPU submission, respectively.
 * If a diagnostic submission cannot be proven finished, fail-stop the
 * isolated executable rather than destroy live resources. */
int32_t evnc_vk_verify_texture(uint32_t width, uint32_t height,
        uint64_t staging_bytes, uint32_t fail_after,
        evnc_vk_admit admit, void *context, int32_t *vk_result);
#endif
