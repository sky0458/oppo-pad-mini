/* SPDX-License-Identifier: MIT */
#define _POSIX_C_SOURCE 200809L
#include "runtime_home.h"

#include <stdio.h>
#include <string.h>

static const char *first_path = "/evnc-test-private/home-one";
static const char *second_path = "/evnc-test-private/home-two";

static void *initialize(void *directory) {
    return evnc_rdp_home_init(directory) ? directory : NULL;
}

static bool matches(const char *key, const char *expected) {
    const char *value = getenv(key);
    return value && strcmp(value, expected) == 0;
}

int main(int argc, char **argv) {
    if (argc != 2 || evnc_rdp_home_init("relative") || evnc_rdp_home_init(NULL)) return 1;
    if (strcmp(argv[1], "existing") == 0) {
        if (!evnc_rdp_home_init(first_path) || !evnc_rdp_home_init(second_path) ||
            !matches("HOME", "/fixture-existing-home")) return 2;
    } else if (strcmp(argv[1], "empty") == 0) {
        if (!evnc_rdp_home_init(first_path) || !evnc_rdp_home_init(second_path) ||
            !matches("HOME", first_path)) return 3;
    } else if (strcmp(argv[1], "parallel") == 0) {
        pthread_t threads[24];
        for (size_t i = 0; i < sizeof(threads) / sizeof(threads[0]); ++i) {
            if (pthread_create(&threads[i], NULL, initialize, (void *)(i % 2 ? first_path : second_path))) return 4;
        }
        for (size_t i = 0; i < sizeof(threads) / sizeof(threads[0]); ++i) {
            void *result = NULL;
            if (pthread_join(threads[i], &result) || !result) return 5;
        }
        const char *chosen = matches("HOME", first_path) ? first_path : second_path;
        if (!matches("HOME", chosen) || !evnc_rdp_home_init("/evnc-test-private/home-three") ||
            !matches("HOME", chosen)) return 6;
    } else return 7;
    if (!matches("XDG_CONFIG_HOME", "/fixture-config") || !matches("TMPDIR", "/fixture-temp")) return 8;
    puts("PASS WinPR process HOME defaults only once; unrelated environment untouched");
    return 0;
}
