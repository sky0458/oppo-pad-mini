package io.github.externalvnc.service;

/** Pacing arithmetic, independent of scheduler, executors or lease ownership. */
final class PresentationTimingPolicy {
    private PresentationTimingPolicy() { }

    static long interval(int fps) { return (1_000_000_000L + fps - 1) / fps; }

    /** Bounded preparation lead; never advances the actual presentation deadline. */
    static long measure(boolean smooth, long captureNs, long lateNs, long serviceNs, long intervalNs) {
        if (!smooth) return Math.max(0L, Math.min(2_000_000L, captureNs - 250_000L));
        long pressure = Math.max(0L, serviceNs - intervalNs * 3 / 4);
        long allowance = Math.min(1_000_000L, Math.max(0L, lateNs) + pressure);
        return Math.min(4_000_000L, Math.max(0L, captureNs) + allowance);
    }
}
