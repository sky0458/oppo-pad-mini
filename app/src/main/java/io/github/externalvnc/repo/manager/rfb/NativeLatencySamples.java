package io.github.externalvnc.repo.manager.rfb;

import java.util.Arrays;

/** Bounded nearest-rank quantiles. Recording allocates nothing. */
final class NativeLatencySamples {
    private static final int CAPACITY = 256;
    private final long[] samples = new long[CAPACITY];
    private int next, count;

    synchronized void record(long nanos) {
        if (nanos < 0) return;
        samples[next] = nanos;
        next = (next + 1) % CAPACITY;
        if (count < CAPACITY) count++;
    }

    private synchronized long[] snapshot() {
        return Arrays.copyOf(samples, count);
    }

    String summary() {
        long[] values = snapshot();
        Arrays.sort(values);
        return values.length + "/" + percentileUs(values, 50) + "/" + percentileUs(values, 95)
                + "/" + percentileUs(values, 99);
    }

    private static long percentileUs(long[] sorted, int percentile) {
        if (sorted.length == 0) return -1;
        int index = (sorted.length * percentile + 99) / 100 - 1;
        long nanos = sorted[index];
        return nanos / 1_000 + (nanos % 1_000 == 0 ? 0 : 1);
    }
}
