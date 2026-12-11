/* SPDX-License-Identifier: MIT */
#include "probe.h"
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void require(int condition, const char *message) {
    if (!condition) {
        fprintf(stderr, "FAIL %s\n", message);
        exit(EXIT_FAILURE);
    }
}

static void check(uint32_t width, uint32_t height, uint64_t staging) {
    struct evnc_vk_report report;
    enum evnc_vk_status status = evnc_vk_probe(width, height, staging, &report);
    printf("probe %ux%u status=%d vk_result=%d format=%u image_bytes=%" PRIu64
           " image_align=%" PRIu64 " staging_bytes=%" PRIu64 " staging_align=%" PRIu64
           " coherent=%u atom=%" PRIu64 " dedicated=%u/%u budget_ext=%u\n",
           width, height, status, report.vk_result, report.format, report.image_bytes,
           report.image_alignment, report.staging_bytes, report.staging_alignment,
           report.staging_host_coherent, report.non_coherent_atom_size,
           report.image_dedicated_required, report.staging_dedicated_required,
           report.memory_budget_available);
    require(status == EVNC_VK_OK, "real Vulkan loader/device/resource probe");
    require(report.image_bytes > 0 && report.image_alignment > 0, "image requirements");
    require(report.staging_bytes >= staging && report.staging_alignment > 0, "buffer requirements");
    require(report.image_heap_bytes >= report.image_bytes, "image heap");
    require(report.staging_heap_bytes >= report.staging_bytes, "staging heap");
    require(report.non_coherent_atom_size > 0, "atom size");
    require(report.max_image_dimension >= width && report.max_image_dimension >= height, "extent");
}

int main(int argc, char **argv) {
    struct evnc_vk_report report;
    memset(&report, 0xff, sizeof(report));
    require(evnc_vk_probe(0, 2160, 8ull << 20, &report) == EVNC_VK_INVALID_ARGUMENT, "zero extent");
    require(report.image_bytes == 0, "invalid result cleared");
    require(evnc_vk_probe(UINT32_MAX, UINT32_MAX, 8ull << 20, &report)
            == EVNC_VK_INVALID_ARGUMENT, "overflowing extent");
    require(evnc_vk_probe(3840, 2160, 17ull << 20, &report) == EVNC_VK_INVALID_ARGUMENT, "staging bound");
    require(evnc_vk_probe(3840, 2160, 0, &report) == EVNC_VK_INVALID_ARGUMENT, "zero staging");
    require(evnc_vk_probe(3840, 2160, 8ull << 20, NULL) == EVNC_VK_INVALID_ARGUMENT, "null report");
    if (argc == 2 && strcmp(argv[1], "--missing-loader") == 0) {
        require(evnc_vk_probe(3840, 2160, 8ull << 20, &report) == EVNC_VK_NO_LOADER, "missing loader fallback");
        require(report.image_bytes == 0, "missing loader leaves no resource report");
        puts("PASS missing loader");
        return EXIT_SUCCESS;
    }
    if (argc == 2 && strcmp(argv[1], "--missing-driver") == 0) {
        require(evnc_vk_probe(3840, 2160, 8ull << 20, &report) != EVNC_VK_OK, "missing driver fallback");
        require(report.image_bytes == 0, "missing driver leaves no resource report");
        puts("PASS missing driver");
        return EXIT_SUCCESS;
    }
    require(argc == 1, "unexpected arguments");
    check(637, 371, 2ull << 20);
    check(3840, 2160, 8ull << 20);
    check(4740, 2160, 8ull << 20);
    check(3840, 2160, 4ull << 20);
    puts("PASS repeated Vulkan device and unbound resource lifecycle");
    return EXIT_SUCCESS;
}
