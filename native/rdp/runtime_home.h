/* SPDX-License-Identifier: MIT */
#ifndef EVNC_RDP_RUNTIME_HOME_H
#define EVNC_RDP_RUNTIME_HOME_H

#include <pthread.h>
#include <stdbool.h>
#include <stdlib.h>

/* Pinned FreeRDP requires HOME before it creates the settings object. Android
 * apps may not have one. The process gets a default only when it had none;
 * context-specific FreeRDP paths are set separately by the bridge. */
static inline bool evnc_rdp_home_init(const char *private_directory) {
    static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
    static bool ready;
    if (!private_directory || private_directory[0] != '/' || pthread_mutex_lock(&lock) != 0) return false;
    if (!ready) {
        const char *home = getenv("HOME");
        ready = (home && *home) || setenv("HOME", private_directory, home != NULL) == 0;
    }
    const bool initialized = ready;
    pthread_mutex_unlock(&lock);
    return initialized;
}

#endif
