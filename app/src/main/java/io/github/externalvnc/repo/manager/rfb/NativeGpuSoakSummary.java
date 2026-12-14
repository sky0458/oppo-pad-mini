package io.github.externalvnc.repo.manager.rfb;

/** Reader-owned 30s transport counter deltas; GPU counts are independently
 * sampled, not an atomic cross-counter snapshot or physical display proof. */
final class NativeGpuSoakSummary {
    record Counts(long submitted, long unchanged, long rejected, long bytes, long intervals, long over50ms) { }
    private static final Counts ZERO = new Counts(0, 0, 0, 0, 0, 0);
    private Counts previous = ZERO;

    void prime(NativeGpuMetrics gpu) {
        previous = gpu == null ? ZERO : gpu.soakCounts();
    }

    String report(NativeGpuMetrics gpu, long elapsed) {
        if (gpu == null || elapsed <= 0) return " gpuSoak=unavailable";
        Counts next = gpu.soakCounts();
        long submitted = next.submitted() - previous.submitted();
        String result = " gpuSoak=transport gpuSubmitsDelta=" + submitted
                + " gpuSubmitFps=" + (submitted * 1e9 / elapsed)
                + " gpuUnchangedDelta=" + (next.unchanged() - previous.unchanged())
                + " gpuRejectedDelta=" + (next.rejected() - previous.rejected())
                + " gpuUploadBytesDelta=" + (next.bytes() - previous.bytes())
                + " gpuIntervalsDelta=" + (next.intervals() - previous.intervals())
                + " gpuOver50msDelta=" + (next.over50ms() - previous.over50ms())
                + gpu.soakLatencyReport();
        previous = next;
        return result;
    }
}
