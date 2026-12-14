package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.GpuPresentationTiming;
import org.junit.Test;
import static org.junit.Assert.assertTrue;

public class NativeGpuMetricsTest {
    @Test public void sharedArenaIsNotChargedTwiceAndDirectDrawIsNotANoop() {
        var metrics = new NativeGpuMetrics();
        metrics.sharedArena(100356096);
        long[] sample = new long[GpuPresentationTiming.LENGTH];
        sample[GpuPresentationTiming.KIND] = 2;
        sample[GpuPresentationTiming.NATIVE_VALID] = GpuPresentationTiming.DIRECT_SCHEMA;
        sample[GpuPresentationTiming.DIRECT_PUBLISH] = 17000;
        sample[GpuPresentationTiming.DIRECT_DRAW] = 3800000;
        metrics.proof(sample);
        metrics.finished(true, 0, 7800000, true);
        String report = metrics.report(1000);
        assertTrue(report.contains("gpuAcceptedSubmissions=1 gpuAcceptedUnchanged=0"));
        assertTrue(report.contains("gpuAcceptedUploadBytes=0"));
        assertTrue(report.contains("gpuCanonicalPhysicalBytes=100356096"));
        assertTrue(report.contains("uvppCpuAccessibleBytes=100356096"));
        assertTrue(report.contains("uvppDirectProofs=1"));
        assertTrue(report.contains("gpuExclusiveBytes=0 gpuCombinedLimitBytes=167772160"));
        assertTrue(report.contains("uvppTablePublishHost=1/17/17/17"));
        assertTrue(report.contains("uvppGraphicsDevice=1/3800/3800/3800"));
        sample[GpuPresentationTiming.DIRECT_DRAW] = 0;
        metrics.proof(sample);
        assertTrue(metrics.report(2000).contains("uvppGraphicsDevice=1/3800/3800/3800"));
    }

    @Test public void cadenceSeparatesOutputsGeometryAndValidatedComputePayloads() {
        var metrics = new NativeGpuMetrics();
        long[] sample = new long[GpuPresentationTiming.LENGTH];
        sample[GpuPresentationTiming.KIND] = 1;
        sample[GpuPresentationTiming.NATIVE_VALID] = 1;
        sample[GpuPresentationTiming.NATIVE_CHUNKS] = 1;
        sample[GpuPresentationTiming.CHUNKS] = 1;
        sample[GpuPresentationTiming.NATIVE_FENCES] = 1;
        sample[GpuPresentationTiming.NATIVE_FILL] = 3000;
        long mib = 1024 * 1024;
        metrics.acceptedChange(1, 7, 2, mib, metrics.proof(sample)); // Transfer
        sample[GpuPresentationTiming.COMPUTE_CHUNKS] = 1;
        metrics.acceptedChange(1001, 7, 2, 4 * mib - 4, metrics.proof(sample));
        metrics.acceptedChange(2001, 7, 2, 4 * mib, metrics.proof(sample));
        metrics.acceptedChange(3001, 7, 2, 16 * mib, metrics.proof(sample));
        metrics.acceptedChange(4001, 7, 2, 32 * mib, metrics.proof(sample));
        sample[GpuPresentationTiming.NATIVE_VALID] = 0;
        metrics.acceptedChange(5001, 7, 2, 16 * mib, metrics.proof(sample));
        String result = metrics.report(1);
        assertTrue(result.contains("gpuAcceptedInterval=5/1/1/1"));
        assertTrue(result.contains("gpuComputeFillUnder4MiB=1/3/3/3"));
        assertTrue(result.contains("gpuComputeFill4To16MiB=1/3/3/3"));
        assertTrue(result.contains("gpuComputeFill16To32MiB=2/3/3/3"));
        metrics.acceptedChange(8001, 8, 2, mib, 1000);
        assertTrue(metrics.report(2).contains("gpuAcceptedInterval=0/-1/-1/-1"));
        metrics.acceptedChange(9001, 8, 3, 16 * mib, 1000);
        assertTrue(metrics.report(3).contains("gpuComputeFillUnder4MiB=0/-1/-1/-1"));
    }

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

    @Test public void nativeUploadTimingRequiresExactChunkAndFenceEvidenceAndIgnoresNoop() {
        var metrics = new NativeGpuMetrics();
        long[] sample = new long[GpuPresentationTiming.LENGTH];
        sample[GpuPresentationTiming.KIND] = 2;
        sample[GpuPresentationTiming.CHUNKS] = 3;
        sample[GpuPresentationTiming.NATIVE_CHUNKS] = 3;
        sample[GpuPresentationTiming.NATIVE_FENCES] = 3;
        sample[GpuPresentationTiming.NATIVE_VALID] = 1;
        sample[GpuPresentationTiming.NATIVE_FILL] = 3000;
        sample[GpuPresentationTiming.NATIVE_FENCE_OBSERVED] = 9000;
        sample[GpuPresentationTiming.RECORD_RESET] = 2000;
        sample[GpuPresentationTiming.RECORD_CPU] = 5000;
        sample[GpuPresentationTiming.RECORD_CACHE_HITS] = 1;
        metrics.proof(sample);
        sample[GpuPresentationTiming.NATIVE_FENCES] = 2;
        metrics.proof(sample);
        sample[GpuPresentationTiming.NATIVE_FENCES] = 3;
        sample[GpuPresentationTiming.KIND] = 0;
        metrics.proof(sample);
        String report = metrics.report(1);
        assertTrue(report.contains("gpuUploadNativeFillHost=1/3/3/3"));
        assertTrue(report.contains("gpuUploadFenceObservedElapsed=1/9/9/9"));
        assertTrue(report.contains("gpuRendererProofs=3"));
        assertTrue(report.contains("gpuRecordResetHost=1/2/2/2"));
        assertTrue(report.contains("gpuRecordThreadCpu=1/5/5/5"));
        assertTrue(report.contains("gpuRecordCacheHits=1 gpuRecordCacheBuilds=0"));
    }

    @Test public void fusedSingleBandDoesNotInventStandaloneFenceOrPresentTiming() {
        var metrics = new NativeGpuMetrics();
        long[] sample = new long[GpuPresentationTiming.LENGTH];
        sample[GpuPresentationTiming.KIND] = 1;
        sample[GpuPresentationTiming.CHUNKS] = 1;
        sample[GpuPresentationTiming.FUSED_ROUTE] = 1;
        sample[GpuPresentationTiming.NATIVE_CHUNKS] = 1;
        sample[GpuPresentationTiming.NATIVE_FUSED] = 1;
        sample[GpuPresentationTiming.NATIVE_VALID] = 1;
        sample[GpuPresentationTiming.NATIVE_FILL] = 4000;
        metrics.proof(sample);
        sample[GpuPresentationTiming.NATIVE_FENCES] = 1; // wrong: fused is not standalone
        metrics.proof(sample);
        sample[GpuPresentationTiming.CHUNKS] = 2;
        sample[GpuPresentationTiming.NATIVE_CHUNKS] = 2;
        sample[GpuPresentationTiming.NATIVE_FENCE_OBSERVED] = 7000;
        metrics.proof(sample);
        String report = metrics.report(1);
        assertTrue(report.contains("gpuFusedUploadProofs=3"));
        assertTrue(report.contains("gpuUploadNativeFillHost=2/4/4/4"));
        assertTrue(report.contains("gpuUploadFenceObservedElapsed=1/7/7/7"));
        assertTrue(report.contains("gpuUploadFenceScope=standaloneOnly"));
    }

    @Test public void transferApiMeasuresOnlyActualCallsAndRejectsInconsistentProofs() {
        var metrics = new NativeGpuMetrics();
        long[] sample = new long[GpuPresentationTiming.LENGTH];
        sample[GpuPresentationTiming.KIND] = 1;
        sample[GpuPresentationTiming.CHUNKS] = 2;
        sample[GpuPresentationTiming.NATIVE_CHUNKS] = 2;
        sample[GpuPresentationTiming.NATIVE_FENCES] = 1;
        sample[GpuPresentationTiming.FUSED_ROUTE] = 1;
        sample[GpuPresentationTiming.NATIVE_FUSED] = 1;
        sample[GpuPresentationTiming.NATIVE_VALID] = 1;
        sample[GpuPresentationTiming.API_VALID] = 1;
        sample[GpuPresentationTiming.RECORD_CACHE_HITS] = 1;
        sample[GpuPresentationTiming.API_TO_TRANSFER_CALLS] = 1;
        sample[GpuPresentationTiming.API_COPY_CALLS] = 1;
        sample[GpuPresentationTiming.API_TO_SAMPLE_CALLS] = 1;
        sample[GpuPresentationTiming.API_TO_TRANSFER] = 3000;
        sample[GpuPresentationTiming.API_COPY] = 120000;
        sample[GpuPresentationTiming.API_TO_SAMPLE] = 5000;
        metrics.proof(sample);
        sample[GpuPresentationTiming.API_COPY_CALLS] = 2; // inconsistent
        metrics.proof(sample);
        sample[GpuPresentationTiming.RECORD_CACHE_HITS] = 2;
        for (int i = GpuPresentationTiming.API_TO_TRANSFER; i <= GpuPresentationTiming.API_TO_SAMPLE_CALLS; i++)
            sample[i] = 0; // replay: no new call
        metrics.proof(sample);
        String report = metrics.report(1);
        assertTrue(report.contains("gpuApiToTransferHost=1/3/3/3 gpuApiToTransferCalls=1"));
        assertTrue(report.contains("gpuApiCopyHost=1/120/120/120 gpuApiCopyCalls=1"));
        assertTrue(report.contains("gpuApiToSampleHost=1/5/5/5 gpuApiToSampleCalls=1"));
    }

    @Test public void computeAndTransferCountersRequireConsistentNativeRouteProof() {
        var metrics = new NativeGpuMetrics();
        long[] sample = new long[GpuPresentationTiming.LENGTH];
        sample[GpuPresentationTiming.KIND] = 1;
        sample[GpuPresentationTiming.CHUNKS] = 2;
        sample[GpuPresentationTiming.NATIVE_CHUNKS] = 2;
        sample[GpuPresentationTiming.NATIVE_FENCES] = 1;
        sample[GpuPresentationTiming.FUSED_ROUTE] = 1;
        sample[GpuPresentationTiming.NATIVE_FUSED] = 1;
        sample[GpuPresentationTiming.NATIVE_VALID] = 1;
        sample[GpuPresentationTiming.COMPUTE_CHUNKS] = 2;
        sample[GpuPresentationTiming.COMPUTE_FIXED_DRAWS] = 1;
        metrics.proof(sample);
        sample[GpuPresentationTiming.COMPUTE_FIXED_DRAWS] = 2;
        metrics.proof(sample);
        sample[GpuPresentationTiming.COMPUTE_CHUNKS] = 1;
        sample[GpuPresentationTiming.COMPUTE_FIXED_DRAWS] = 1;
        metrics.proof(sample);
        sample[GpuPresentationTiming.COMPUTE_CHUNKS] = 0;
        metrics.proof(sample); // contradictory draw proof: not transfer
        sample[GpuPresentationTiming.COMPUTE_FIXED_DRAWS] = 0;
        metrics.proof(sample);
        String report = metrics.report(1);
        assertTrue(report.contains("gpuComputeChunks=2 gpuComputeFixedDraws=1 gpuTransferChunks=2"));
    }

    @Test public void actualAllocationIsSeparateFromDriverMemoryAndInvalidSampleDoesNotReplaceIt() {
        var metrics = new NativeGpuMetrics();
        metrics.allocation(33_177_600, 8_388_608, 8_388_608, 44);
        metrics.allocation(Long.MAX_VALUE, 8, 8, 44);
        String report = metrics.report(10);
        assertTrue(report.contains("gpuImageAllocationBytes=33177600"));
        assertTrue(report.contains("gpuStagingAllocationBytes=8388608"));
        assertTrue(report.contains("gpuAppAllocationBytes=41566208"));
        assertTrue(report.contains("gpuStagingCapacityBytes=8388608"));
        assertTrue(report.contains("gpuSystemSwapchainBytes=unavailable"));
    }

    @Test public void sparseWaitsExcludeIdleReasonsAndRejectInconsistentTotals() {
        var metrics = new NativeGpuMetrics();
        long[] s = new long[GpuPresentationTiming.LENGTH];
        s[GpuPresentationTiming.KIND] = 1;
        s[GpuPresentationTiming.BUSY_COUNT] = 3;
        s[GpuPresentationTiming.BUSY_GAP] = 9000;
        s[GpuPresentationTiming.PREVIOUS_POLLS] = 2;
        s[GpuPresentationTiming.PREVIOUS_GAP] = 8000;
        s[GpuPresentationTiming.WSI_POLLS] = 1;
        s[GpuPresentationTiming.WSI_GAP] = 1000;
        metrics.proof(s);
        s[GpuPresentationTiming.PREVIOUS_GAP]++;
        metrics.proof(s);
        String report = metrics.report(1);
        assertTrue(report.contains("gpuPreviousPolls=2 gpuPreviousWakeNs=8000 gpuPreviousWakeGap=1/8/8/8"));
        assertTrue(report.contains("gpuStandalonePolls=0 gpuStandaloneWakeNs=0 gpuStandaloneWakeGap=0/-1/-1/-1"));
        assertTrue(report.contains("gpuWsiPolls=1 gpuWsiWakeNs=1000 gpuWsiWakeGap=1/1/1/1"));
    }

    @Test public void uhdBudgetIsTiedToTheAdmittedPayloadAndDoesNotLeakToFallback() {
        var metrics = new NativeGpuMetrics();
        long mib = 1024L * 1024;
        metrics.allocation(33_316_864, 32 * mib, 32 * mib - 1024, 37);
        metrics.allocation(33_316_864, 32 * mib, 16 * mib - 1024, 37);
        String report = metrics.report(10);
        assertTrue(report.contains("gpuStagingCapacityBytes=33553408"));
        assertTrue(report.contains("gpuAppBudgetLimitBytes=" + 76 * mib));
        assertTrue(report.contains("gpuCombinedLimitBytes=" + 236 * mib));
        metrics.allocation(33_316_864, 16 * mib, 16 * mib - 1024, 37);
        assertTrue(metrics.report(20).contains("gpuAppBudgetLimitBytes=" + 56 * mib));
    }

    @Test public void conservativeSourceDamageIsSeparateFromPlannerExpansionAndAcceptance() {
        var metrics = new NativeGpuMetrics();
        long[] s = new long[GpuPresentationTiming.LENGTH];
        s[GpuPresentationTiming.KIND] = 1;
        s[GpuPresentationTiming.DAMAGE_SOURCE] = 64;
        s[GpuPresentationTiming.DAMAGE_PLANNED] = 96;
        s[GpuPresentationTiming.DAMAGE_BOUNDING] = 256;
        s[GpuPresentationTiming.DAMAGE_REGIONS] = 2;
        metrics.proof(s);
        metrics.finished(true, 96, 1000);
        s[GpuPresentationTiming.DAMAGE_SOURCE] = 100; // insufficient coverage
        metrics.proof(s);
        s[GpuPresentationTiming.DAMAGE_SOURCE] = 65; // unaligned
        metrics.proof(s);
        s[GpuPresentationTiming.DAMAGE_SOURCE] = 64;
        s[GpuPresentationTiming.DAMAGE_REGIONS] = 33;
        metrics.proof(s);
        s[GpuPresentationTiming.DAMAGE_REGIONS] = 2;
        s[GpuPresentationTiming.KIND] = 2; // false seed, unequal bytes
        metrics.proof(s);
        s[GpuPresentationTiming.KIND] = 0; // unchanged never carries damage
        metrics.proof(s);
        String report = metrics.report(1);
        assertTrue(report.contains("gpuDamageProofs=1"));
        assertTrue(report.contains("gpuDamageSourceBytes=64"));
        assertTrue(report.contains("gpuDamagePlannedBytes=96"));
        assertTrue(report.contains("gpuDamageBoundingBytes=256"));
        assertTrue(report.contains("gpuDamageRegions=2"));
        assertTrue(report.contains("gpuAcceptedUploadBytes=96"));
    }

}
