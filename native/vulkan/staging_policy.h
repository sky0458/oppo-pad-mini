/* SPDX-License-Identifier: MIT */
#ifndef EVNC_STAGING_POLICY_H
#define EVNC_STAGING_POLICY_H
#include <stdbool.h>
#include <stdint.h>

#define EVNC_COMPUTE_META_BYTES 1024u
#define EVNC_STANDARD_STAGING_BYTES (16u * 1024 * 1024)
#define EVNC_UHD_STAGING_BYTES (32u * 1024 * 1024)

/* Allocation size, before reserving the Compute metadata tail. */
static inline bool evnc_staging_allowed(uint32_t width, uint32_t height, bool compute,
        uint64_t bytes) {
    if (bytes <= EVNC_STANDARD_STAGING_BYTES) return bytes != 0;
    return compute && bytes == EVNC_UHD_STAGING_BYTES
        && ((width == 3840 && height == 2160) || (width == 2160 && height == 3840));
}
#endif
