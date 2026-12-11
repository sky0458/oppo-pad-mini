package io.github.externalvnc.service;

import java.util.function.LongSupplier;
import java.util.function.ObjLongConsumer;

/** Worker-owned, sparse same-call observation. No retained frame or additional clock. */
final class PresenterCpuSampler {
    private static final long INTERVAL_NS = 2_000_000_000L;
    private final LongSupplier cpuClock;
    private final ObjLongConsumer<String> report;
    private long nextSampleNs = Long.MIN_VALUE;

    PresenterCpuSampler(LongSupplier cpuClock, ObjLongConsumer<String> report) {
        this.cpuClock = cpuClock;
        this.report = report;
    }

    long begin(long now) {
        if (now < nextSampleNs) return -1;
        nextSampleNs = now + INTERVAL_NS;
        return cpuTime();
    }

    long measure(long cpuStart, long wall, long bytes) {
        if (cpuStart < 0 || bytes <= 0 || wall <= 0) return -1;
        long cpuEnd = cpuTime();
        if (cpuEnd < cpuStart) return -1;
        long cpu = cpuEnd - cpuStart;
        return cpu <= wall ? cpu : -1;
    }

    // Keep string construction and diagnostic admission outside ownership.
    void publish(long cpu, long returnedAt, long wall, long generation, long revision) {
        if (cpu < 0) return;
        try {
            report.accept("schemaVersion=1 sampledAtNs=" + returnedAt + " sampledPostCpuNs=" + cpu
                    + " sampledPostWallNs=" + wall + " sampledPostOffCpuNs=" + (wall - cpu)
                    + " lastPostOutputRevision=" + revision + " cpuScope=ordinaryPostCall", generation);
        } catch (RuntimeException ignored) {
            // Diagnostic sinks must not change the outcome of an already completed Post.
        }
    }

    private long cpuTime() {
        try {
            return cpuClock.getAsLong();
        } catch (RuntimeException unavailable) {
            return -1;
        }
    }
}
