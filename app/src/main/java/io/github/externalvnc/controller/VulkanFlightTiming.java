package io.github.externalvnc.controller;

import io.github.externalvnc.common.GpuPresentationTiming;
import java.util.Arrays;
import java.util.function.LongSupplier;

/** One reusable timing array per GPU owner. No allocations during a flight. */
final class VulkanFlightTiming {
    private final long[] values = new long[GpuPresentationTiming.LENGTH];
    private final LongSupplier clock;
    private long started, busyReturned;
    private boolean waiting;

    VulkanFlightTiming(LongSupplier clock) { this.clock = clock; }

    void reset() {
        Arrays.fill(values, 0);
        started = clock.getAsLong();
        waiting = false;
    }

    long begin() {
        long now = clock.getAsLong();
        if (waiting) values[GpuPresentationTiming.BUSY_GAP] += Math.max(0, now - busyReturned);
        waiting = false;
        return now;
    }

    void end(int stage, long began, VulkanLeasePump.Result result) {
        long now = clock.getAsLong();
        values[stage] += Math.max(0, now - began);
        if (result == VulkanLeasePump.Result.BUSY) {
            waiting = true;
            busyReturned = now;
            values[GpuPresentationTiming.BUSY_COUNT]++;
        }
        if (stage == GpuPresentationTiming.UPLOAD && result == VulkanLeasePump.Result.PROGRESS)
            values[GpuPresentationTiming.CHUNKS]++;
        values[GpuPresentationTiming.ELAPSED] = Math.max(0, now - started);
    }

    void markFused() { values[GpuPresentationTiming.FUSED_ROUTE] = 1; }

    long[] nativeDestination() { return values; }

    long[] sample(int kind) {
        values[GpuPresentationTiming.KIND] = kind;
        return values;
    }
}
