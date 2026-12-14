package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.GpuPresentationTiming;
import java.util.concurrent.atomic.AtomicLong;

/** Renderer-proof timing and scheduler-accepted counts are intentionally separate.
 * The worker writes bounded rolling samples; the reader emits at most one report
 * per existing NativePlaneMetrics interval. No pixel retention or per-frame arrays. */
final class NativeGpuMetrics {
    private final NativeLatencySamples[] stages = new NativeLatencySamples[GpuPresentationTiming.STAGE_COUNT];
    private final NativeLatencySamples[] uploadStages = new NativeLatencySamples[5];
    private final NativeGpuRecordMetrics recordStages = new NativeGpuRecordMetrics();
    private final NativeGpuWaitMetrics waits = new NativeGpuWaitMetrics();
    private final NativeGpuDamageMetrics damage = new NativeGpuDamageMetrics();
    private final NativeLatencySamples elapsed = new NativeLatencySamples(), busyGap = new NativeLatencySamples();
    private final AtomicLong proofs = new AtomicLong(), seeds = new AtomicLong(), deltas = new AtomicLong();
    private final AtomicLong fusedProofs = new AtomicLong(), directProofs = new AtomicLong();
    private final AtomicLong busy = new AtomicLong(), chunks = new AtomicLong(), accepted = new AtomicLong();
    private final AtomicLong unchanged = new AtomicLong(), rejected = new AtomicLong(), bytes = new AtomicLong();
    private final NativeLatencySamples publish = new NativeLatencySamples(), draw = new NativeLatencySamples();
    private final NativeLatencySamples leaseAge = new NativeLatencySamples();
    private long lastReport, lastAccepted, lastUnchanged;
    private volatile Allocation allocation;
    private volatile long sharedBytes;
    private volatile NativeGpuCadence cadence;

    NativeGpuMetrics() {
        for (int i = 0; i < stages.length; i++) stages[i] = new NativeLatencySamples();
        for (int i = 0; i < uploadStages.length; i++) uploadStages[i] = new NativeLatencySamples();
    }

    private static final long MIB = 1024L * 1024;

    private record Allocation(long image, long staging, long capacity, long format, long limit) {
        String report() {
            return " gpuAllocationScope=lastAdmittedOwner gpuImageAllocationBytes=" + image
                    + " gpuStagingAllocationBytes=" + staging + " gpuStagingCapacityBytes=" + capacity
                    + " gpuAppAllocationBytes=" + (image + staging) + " gpuTextureFormat=" + format
                    + " gpuAppBudgetLimitBytes=" + limit + " gpuCombinedLimitBytes=" + (160 * MIB + limit);
        }
    }

    void allocation(long image, long staging, long capacity, long format) {
        // The worker reports usable pixel capacity after the Compute metadata tail.
        boolean uhd = capacity == 32 * MIB - 1024 && staging >= 32 * MIB
                && image >= 3840L * 2160 * Integer.BYTES;
        long limit = (uhd ? 76 : 56) * MIB;
        if (image <= 0 || staging <= 0 || capacity <= 0 || capacity > staging
                || image > limit || staging > limit - image || format <= 0) return;
        sharedBytes = 0;
        allocation = new Allocation(image, staging, capacity, format, limit);
    }

    void sharedArena(long actual) {
        if (actual <= 0 || actual > 160 * MIB) return;
        allocation = null;
        sharedBytes = actual;
    }

    private String allocationReport() {
        long shared = sharedBytes;
        if (shared > 0) return " gpuAllocationScope=sharedCanonical gpuSharedAccessibleBytes=" + shared
                + " uvppCpuAccessibleBytes=" + shared + " gpuCanonicalPhysicalBytes=" + shared
                + " gpuImageAllocationBytes=0 gpuStagingAllocationBytes=0 gpuAppAllocationBytes=0"
                + " gpuStagingCapacityBytes=0 gpuExclusiveBytes=0 gpuCombinedLimitBytes=" + 160 * MIB
                + " gpuSystemSwapchainBytes=unavailable gpuActualHeapBudget=unavailable";
        Allocation sample = allocation;
        return (sample == null ? " gpuAllocationScope=unavailable" : sample.report())
                + " gpuSystemSwapchainBytes=unavailable gpuActualHeapBudget=unavailable";
    }

    /** Return validated Compute fill time for the owning delivery, pending scheduler acceptance. */
    long proof(long[] sample) {
        if (sample == null || sample.length != GpuPresentationTiming.LENGTH) return -1;
        long fill = -1;
        long kind = sample[GpuPresentationTiming.KIND];
        if (kind < 0 || kind > 2) return -1;
        for (long value : sample) if (value < 0) return -1;
        stages[GpuPresentationTiming.PLAN].record(sample[GpuPresentationTiming.PLAN]);
        stages[GpuPresentationTiming.ACK].record(sample[GpuPresentationTiming.ACK]);
        if (kind != 0) {
            (kind == 2 ? seeds : deltas).incrementAndGet();
            fill = changedProof(sample, kind);
        }
        elapsed.record(sample[GpuPresentationTiming.ELAPSED]);
        busyGap.record(sample[GpuPresentationTiming.BUSY_GAP]);
        busy.addAndGet(sample[GpuPresentationTiming.BUSY_COUNT]);
        chunks.addAndGet(sample[GpuPresentationTiming.CHUNKS]);
        proofs.incrementAndGet();
        return fill;
    }

    private long changedProof(long[] sample, long kind) {
        if (sample[GpuPresentationTiming.NATIVE_VALID] == GpuPresentationTiming.DIRECT_SCHEMA) {
            stages[GpuPresentationTiming.PRESENT].record(sample[GpuPresentationTiming.PRESENT]);
            directProofs.incrementAndGet();
            long publication = sample[GpuPresentationTiming.DIRECT_PUBLISH];
            long execution = sample[GpuPresentationTiming.DIRECT_DRAW];
            if (publication > 0) publish.record(publication);
            if (execution > 0) draw.record(execution);
            return -1;
        }
        recordChangedStages(sample);
        long fill = recordUploadStages(sample);
        damage.record(sample, kind);
        waits.record(sample);
        return fill;
    }

    private void recordChangedStages(long[] sample) {
        boolean fused = sample[GpuPresentationTiming.FUSED_ROUTE] == 1;
        int last = fused ? GpuPresentationTiming.UPLOAD : GpuPresentationTiming.PRESENT;
        for (int i = GpuPresentationTiming.BEGIN; i <= last; i++) stages[i].record(sample[i]);
        if (fused) fusedProofs.incrementAndGet();
    }

    private long recordUploadStages(long[] sample) {
        long count = sample[GpuPresentationTiming.NATIVE_CHUNKS];
        long fused = sample[GpuPresentationTiming.NATIVE_FUSED];
        if (sample[GpuPresentationTiming.NATIVE_VALID] != 1 || count <= 0 || fused > 1
                || fused != sample[GpuPresentationTiming.FUSED_ROUTE]
                || count != sample[GpuPresentationTiming.CHUNKS]
                || count - fused != sample[GpuPresentationTiming.NATIVE_FENCES]) return -1;
        // Fused record/submit includes the actual draw; its final fence was
        // deliberately not waited before ACK. Never record a fake zero wait.
        int observed = count == fused ? uploadStages.length - 1 : uploadStages.length;
        for (int i = 0; i < observed; i++)
            uploadStages[i].record(sample[GpuPresentationTiming.NATIVE_FILL + i]);
        recordStages.record(sample);
        return sample[GpuPresentationTiming.COMPUTE_CHUNKS] == count
                && sample[GpuPresentationTiming.COMPUTE_FIXED_DRAWS] == fused
                && sample[GpuPresentationTiming.RECORD_CACHE_HITS] == 0
                && sample[GpuPresentationTiming.RECORD_CACHE_BUILDS] == 0
                ? sample[GpuPresentationTiming.NATIVE_FILL] : -1;
    }

    private String uploadReport() {
        return " gpuFusedUploadProofs=" + fusedProofs.get()
                + " gpuUploadHostScope=includesFusedDraw gpuUploadFenceScope=standaloneOnly"
                + " gpuUploadNativeFillHost=" + uploadStages[0].summary()
                + " gpuUploadNativeFlushHost=" + uploadStages[1].summary()
                + " gpuUploadNativeRecordHost=" + uploadStages[2].summary()
                + " gpuUploadNativeSubmitHost=" + uploadStages[3].summary()
                + " gpuUploadFenceObservedElapsed=" + uploadStages[4].summary() + recordStages.report();
    }

    void finished(boolean confirmed, long uploaded, long ageNs) {
        finished(confirmed, uploaded, ageNs, uploaded > 0);
    }

    void finished(boolean confirmed, long uploaded, long ageNs, boolean changed) {
        if (!confirmed || uploaded < 0) {
            rejected.incrementAndGet();
            return;
        }
        if (!changed) unchanged.incrementAndGet();
        else {
            bytes.addAndGet(uploaded);
            accepted.incrementAndGet();
        }
        leaseAge.record(ageNs);
    }

    private final AtomicLong intervals = new AtomicLong(), over50ms = new AtomicLong();

    void acceptedChange(long now, long output, long generation, long uploaded, long computeFillNs) {
        NativeGpuCadence current = cadence;
        if (current == null || !current.matches(output, generation)) {
            current = new NativeGpuCadence(output, generation);
            cadence = current;
        }
        long gap = current.changed(now, uploaded, computeFillNs);
        if (gap >= 0) intervals.incrementAndGet();
        if (gap > 50_000_000L) over50ms.incrementAndGet();
    }

    private String cadenceReport() {
        NativeGpuCadence current = cadence;
        return current == null ? "" : current.report();
    }

    NativeGpuSoakSummary.Counts soakCounts() {
        return new NativeGpuSoakSummary.Counts(accepted.get(), unchanged.get(), rejected.get(), bytes.get(),
                intervals.get(), over50ms.get());
    }

    String soakLatencyReport() {
        return " gpuSoakLeaseAge=" + leaseAge.summary()
                + " gpuSoakRecordHost=" + uploadStages[2].summary();
    }

    String report(long now) {
        long submits = accepted.get(), noops = unchanged.get();
        long interval = lastReport == 0 ? 0 : now - lastReport;
        double fps = interval <= 0 ? -1 : (submits - lastAccepted) * 1e9 / interval;
        double logical = interval <= 0 ? -1 : (submits - lastAccepted + noops - lastUnchanged) * 1e9 / interval;
        lastReport = now;
        lastAccepted = submits;
        lastUnchanged = noops;
        return " gpuRendererProofs=" + proofs.get() + " gpuSeedProofs=" + seeds.get() + " gpuDeltaProofs=" + deltas.get()
                + " gpuAcceptedSubmissions=" + submits + " gpuAcceptedUnchanged=" + noops
                + " gpuRejectedLeases=" + rejected.get() + " gpuAcceptedUploadBytes=" + bytes.get()
                + " gpuUploadChunks=" + chunks.get() + " gpuBusyPolls=" + busy.get()
                + " gpuAcceptedSubmitFps=" + fps + " gpuLogicalAckFps=" + logical
                + " gpuLatencyScope=last256RendererProofs gpuTimingTuple=count/p50us/p95us/p99us"
                + " gpuPlanHost=" + stages[GpuPresentationTiming.PLAN].summary()
                + " gpuBeginHost=" + stages[GpuPresentationTiming.BEGIN].summary()
                + " gpuUploadHost=" + stages[GpuPresentationTiming.UPLOAD].summary()
                + " gpuCommitHost=" + stages[GpuPresentationTiming.COMMIT].summary()
                + " gpuPresentHost=" + stages[GpuPresentationTiming.PRESENT].summary()
                + " gpuAckHost=" + stages[GpuPresentationTiming.ACK].summary()
                + " gpuLogicalSubmitElapsed=" + elapsed.summary() + " gpuBusyWakeGap=" + busyGap.summary()
                + " gpuAcceptedLeaseAge=" + leaseAge.summary() + " gpuActualDisplayFps=unavailable"
                + " uvppDirectProofs=" + directProofs.get()
                + " uvppTablePublishHost=" + publish.summary() + " uvppGraphicsDevice=" + draw.summary()
                + (sharedBytes > 0 ? " gpuExecutionTime=timestampIfAvailable" : " gpuExecutionTime=unavailable")
                + uploadReport() + damage.report() + waits.report() + allocationReport() + cadenceReport();
    }
}
