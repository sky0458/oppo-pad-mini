package io.github.externalvnc.repo.manager.rfb;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class NativeGpuSoakSummaryTest {
    @Test public void gapsAreStrictlyOverFiftyMillisecondsAndNeverCrossOutputs() {
        var soak = new NativeGpuSoakSummary();
        var gpu = new NativeGpuMetrics();
        gpu.acceptedChange(1, 1, 1, 8, 0);
        gpu.acceptedChange(50_000_001L, 1, 1, 8, 0);
        gpu.acceptedChange(100_000_002L, 1, 1, 8, 0);
        gpu.acceptedChange(999_000_000L, 2, 1, 8, 0);
        assertTrue(soak.report(gpu, 1_000_000_000L).contains("gpuIntervalsDelta=2 gpuOver50msDelta=1"));
        assertTrue(soak.report(gpu, 1_000_000_000L).contains("gpuIntervalsDelta=0 gpuOver50msDelta=0"));
    }

    @Test public void lateGpuAdmissionAndUnchangedAreSeparateFromPhysicalDisplay() {
        var soak = new NativeGpuSoakSummary();
        soak.prime(null);
        assertEquals(" gpuSoak=unavailable", soak.report(null, 1_000_000_000L));
        var gpu = new NativeGpuMetrics();
        gpu.finished(true, 64, 1000);
        gpu.finished(true, 0, 2000);
        gpu.finished(false, 64, 3000);
        // Ordinary 2s report must not consume the independent soak deltas.
        gpu.report(1);
        String first = soak.report(gpu, 1_000_000_000L);
        assertTrue(first.contains("gpuSubmitsDelta=1 gpuSubmitFps=1.0"));
        assertTrue(first.contains("gpuUnchangedDelta=1 gpuRejectedDelta=1 gpuUploadBytesDelta=64"));
        assertTrue(first.contains("gpuSoakLeaseAge=2/1/2/2"));
        assertTrue(first.contains("gpuSoakRecordHost=0/-1/-1/-1"));
        String idle = soak.report(gpu, 1_000_000_000L);
        assertTrue(idle.contains("gpuSubmitsDelta=0 gpuSubmitFps=0.0"));
        assertTrue(idle.contains("gpuUnchangedDelta=0 gpuRejectedDelta=0 gpuUploadBytesDelta=0"));
    }

    @Test public void primingExcludesHistoryAndInvalidIntervalDoesNotConsumeCounters() {
        var soak = new NativeGpuSoakSummary();
        var gpu = new NativeGpuMetrics();
        gpu.finished(true, 128, 1000);
        soak.prime(gpu);
        gpu.finished(true, 64, 1000);
        assertEquals(" gpuSoak=unavailable", soak.report(gpu, 0));
        String report = soak.report(gpu, 2_000_000_000L);
        assertTrue(report.contains("gpuSubmitsDelta=1 gpuSubmitFps=0.5"));
        assertTrue(report.contains("gpuUploadBytesDelta=64"));
    }
}
