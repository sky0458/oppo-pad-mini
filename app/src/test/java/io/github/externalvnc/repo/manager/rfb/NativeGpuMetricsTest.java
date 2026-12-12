package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.GpuPresentationTiming;
import org.junit.Test;
import static org.junit.Assert.assertTrue;

public class NativeGpuMetricsTest {
    @Test public void proofAndFinalAcceptanceRemainSeparateWithNoopExcludedFromSubmitRate() {
        var metrics = new NativeGpuMetrics();
        long[] sample = new long[GpuPresentationTiming.LENGTH];
        sample[GpuPresentationTiming.KIND] = 2;
        sample[GpuPresentationTiming.UPLOAD] = 1000;
        sample[GpuPresentationTiming.CHUNKS] = 4;
        sample[GpuPresentationTiming.BUSY_COUNT] = 2;
        metrics.report(1);
        metrics.proof(sample);
        metrics.finished(true, 64, 1000);
        sample[GpuPresentationTiming.KIND] = 0;
        sample[GpuPresentationTiming.CHUNKS] = 0;
        sample[GpuPresentationTiming.BUSY_COUNT] = 0;
        metrics.proof(sample);
        metrics.finished(true, 0, 2000);
        metrics.finished(false, 64, 3000);
        String report = metrics.report(1_000_000_001);
        assertTrue(report.contains("gpuRendererProofs=2"));
        assertTrue(report.contains("gpuSeedProofs=1"));
        assertTrue(report.contains("gpuAcceptedSubmissions=1"));
        assertTrue(report.contains("gpuAcceptedUnchanged=1"));
        assertTrue(report.contains("gpuAcceptedUploadBytes=64"));
        assertTrue(report.contains("gpuRejectedLeases=1"));
        assertTrue(report.contains("gpuAcceptedSubmitFps=1.0"));
        assertTrue(report.contains("gpuLogicalAckFps=2.0"));
        assertTrue(report.contains("gpuUploadHost=1/1/1/1"));
        assertTrue(report.contains("gpuExecutionTime=unavailable"));
    }
}
