package io.github.externalvnc.service;

/** Optional platform thread CPU clock. Host and unsupported implementations return unavailable. */
public interface PresenterCpuClock {
    default long presenterThreadCpuNs() { return -1; }
}
