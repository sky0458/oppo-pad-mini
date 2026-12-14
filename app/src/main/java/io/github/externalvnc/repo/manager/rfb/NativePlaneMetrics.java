package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.NativeFrameSession.Lease;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded transport counters, with no per-rectangle logging or pixel allocations. */
final class NativePlaneMetrics {
    private long transactions, commits, aborted, mvsPackets, affectedPixels;
    private long reserved, peakReserved, nextReport, noDamageSkipped;
    private final AtomicLong acquired = new AtomicLong(), rejected = new AtomicLong();
    private final AtomicLong applied = new AtomicLong(), failedApply = new AtomicLong(), deliveryBytes = new AtomicLong();
    private final AtomicLong publicationWait = new AtomicLong(), publicationHeld = new AtomicLong();
    private final AtomicLong legacyCapture = new AtomicLong();
    private final AtomicLong surfacePosts = new AtomicLong(), surfaceBytes = new AtomicLong();
    private final AtomicLong surfaceFailures = new AtomicLong(), surfaceUnchanged = new AtomicLong();
    private final AtomicLong surfacePeakBuffer = new AtomicLong(), surfaceNs = new AtomicLong();
    private final AtomicLong surfacePostNs = new AtomicLong(), surfaceUnchangedNs = new AtomicLong();
    private final AtomicLong surfaceFailedNs = new AtomicLong();
    private final AtomicLongArray stages = new AtomicLongArray(7);
    private final AtomicLong stageSamples = new AtomicLong();
    private final NativeLatencySamples[] recent = new NativeLatencySamples[9];
    private final NativeLatencySamples windowOpen = new NativeLatencySamples();
    private final NativeLatencySamples windowClose = new NativeLatencySamples();
    private final NativeLatencySamples targetRetire = new NativeLatencySamples();
    private final NativeLatencySamples workerQueue = new NativeLatencySamples();
    final NativeRouteMetrics routes = new NativeRouteMetrics();
    private final AtomicLong outstanding = new AtomicLong(), peakOutstanding = new AtomicLong();
    private long lastRateReport, lastReportedPosts, lastReportedApplied, lastReportedCommits, lastReportedUnchanged;
    private final NativeSoakSummary soak = new NativeSoakSummary();
    private volatile NativeGpuMetrics gpu;
    private final AtomicLong windowOpenFailed = new AtomicLong();
    private long lastPostNs;
    private volatile long lastPostOutput;
    private volatile String presentationThread = "unavailable";

    NativePlaneMetrics() {
        for (int i = 0; i < recent.length; i++) recent[i] = new NativeLatencySamples();
    }

    // Only the sole GPU presentation worker initializes this optional recorder.
    NativeGpuMetrics gpu() {
        NativeGpuMetrics selected = gpu;
        if (selected == null) {
            selected = new NativeGpuMetrics();
            gpu = selected;
        }
        return selected;
    }

    private String gpuReport(long now) {
        NativeGpuMetrics selected = gpu;
        return selected == null ? "" : selected.report(now);
    }

    private long pixelCommits, lastSourceSequence, observedBands, heldBands, closedStripeGroups;
    private final AtomicLong releasedStripeTimeouts = new AtomicLong();
    private final AtomicLong acknowledgedSource = new AtomicLong();

    void sourceCommit(long sequence, boolean damage) {
        lastSourceSequence = sequence;
        if (damage) pixelCommits++;
    }

    void acknowledgedSource(long sequence) { acknowledgedSource.set(sequence); }

    void stripe(FrameStripeGroup.Change change) {
        if (change == FrameStripeGroup.Change.OBSERVED) observedBands++;
        if (change.held()) heldBands++;
        if (change == FrameStripeGroup.Change.COMPLETED) closedStripeGroups++;
    }

    void stripeTimeout() { releasedStripeTimeouts.incrementAndGet(); }

    private String versionReport() {
        return " changedNativeCommits=" + pixelCommits + " lastSourceSequence=" + lastSourceSequence
                + " lastAcknowledgedSource=" + acknowledgedSource.get() + " observedStripeUpdates=" + observedBands
                + " heldStripeUpdates=" + heldBands
                + " completedStripeGroups=" + closedStripeGroups + " stripeTimeouts=" + releasedStripeTimeouts.get();
    }

    void begin() { transactions++; }
    void committed(long sequence) { if (sequence > 0) commits++; }
    void aborted() { aborted++; }
    void noDamageSkipped() { noDamageSkipped++; }
    void rectangle(DecodeResult result) {
        if (result.encodingId() == EncodingId.ARD_MVS) mvsPackets++;
        affectedPixels += result.pixelCount();
    }
    void reserved(long bytes) {
        reserved = bytes;
        peakReserved = Math.max(peakReserved, bytes);
    }
    void acquired(boolean success, long nanos) {
        (success ? acquired : rejected).incrementAndGet();
        if (success) {
            recent[5].record(nanos);
            peakOutstanding.accumulateAndGet(outstanding.incrementAndGet(), Math::max);
        }
    }
    void applied(boolean success) {
        (success ? applied : failedApply).incrementAndGet();
        outstanding.decrementAndGet();
    }
    void delivery(long bytes) { if (bytes >= 0) deliveryBytes.addAndGet(bytes); }
    void publication(long waitNs, long heldNs) {
        publicationWait.addAndGet(waitNs);
        publicationHeld.addAndGet(heldNs);
    }
    void surface(long bytes, long bufferBytes, long nanos) {
        if (bytes > 0) {
            surfacePosts.incrementAndGet();
            surfacePostNs.addAndGet(nanos);
            surfaceBytes.addAndGet(bytes);
            surfacePeakBuffer.accumulateAndGet(bufferBytes, Math::max);
        }
        if (bytes < 0) {
            surfaceFailures.incrementAndGet();
            surfaceFailedNs.addAndGet(nanos);
        } else if (bytes == 0) {
            surfaceUnchanged.incrementAndGet();
            surfaceUnchangedNs.addAndGet(nanos);
        }
        surfaceNs.addAndGet(nanos);
    }
    /** Only successful nonempty posts. Negative or missing stage measurements
     * invalidate the entire sample; no fabricated zero-duration stages. */
    void surfaceStages(Lease lease) {
        for (int i = 0; i < stages.length(); i++) {
            if (lease.surfaceStage(i) < 0) return;
        }
        for (int i = 0; i < stages.length(); i++) {
            long value = lease.surfaceStage(i);
            stages.addAndGet(i, value);
            if (i < 5) recent[i].record(value);
        }
        stageSamples.incrementAndGet();
    }

    /** JNI return is a proxy for Post completion, never physical presentation. */
    void postTiming(long output, long postReturnNs, long durationNs, long leaseAgeNs) {
        presentationThread = Thread.currentThread().getName();
        recent[6].record(durationNs);
        recent[7].record(leaseAgeNs);
        if (lastPostNs != 0 && output == lastPostOutput) recent[8].record(postReturnNs - lastPostNs);
        lastPostNs = postReturnNs;
        lastPostOutput = output;
    }

    void windowOpened(boolean success, long nanos) {
        if (success) windowOpen.record(nanos);
        else windowOpenFailed.incrementAndGet();
    }

    void workerQueue(long nanos) { workerQueue.record(nanos); }
    void windowClosed(long nanos) { windowClose.record(nanos); }
    void targetRetireWait(long nanos) { targetRetire.record(nanos); }

    private String lifecycleReport() {
        return routes.report()
                + " outstandingLeaseCount=" + outstanding.get() + " peakOutstandingLeaseCount=" + peakOutstanding.get()
                + " targetRetireWait=" + targetRetire.summary() + " windowRelease=" + windowClose.summary();
    }

    private String rateReport(long now) {
        long posts = surfacePosts.get(), acknowledgements = applied.get(), unchanged = surfaceUnchanged.get();
        long elapsed = lastRateReport == 0 ? 0 : now - lastRateReport;
        double postFps = lastRateReport == 0 || elapsed <= 0 ? -1 : (posts - lastReportedPosts) * 1e9 / elapsed;
        double ackFps = lastRateReport == 0 || elapsed <= 0 ? -1 : (acknowledgements - lastReportedApplied) * 1e9 / elapsed;
        double commitRate = elapsed <= 0 ? -1 : (commits - lastReportedCommits) * 1e9 / elapsed;
        double unchangedRate = elapsed <= 0 ? -1 : (unchanged - lastReportedUnchanged) * 1e9 / elapsed;
        lastRateReport = now;
        lastReportedCommits = commits;
        lastReportedUnchanged = unchanged;
        lastReportedPosts = posts;
        lastReportedApplied = acknowledgements;
        return " rateWindowNs=" + elapsed + " surfacePostFps=" + postFps + " logicalAckFps=" + ackFps
                + " nativeCommitRate=" + commitRate + " nativeUnchangedRate=" + unchangedRate
                + " visibleChangeFps=unavailable systemBufferTotalBytes=unavailable";
    }

    private String latencyReport() {
        return " presentationWorker=" + presentationThread
                + " nativeLatencyScope=last256SamplesPerMetric nativeLatencyTuple=count/p50us/p95us/p99us"
                + " windowOpen=" + windowOpen.summary() + " windowOpenFailed=" + windowOpenFailed.get()
                + " presentationWorkerQueue=" + workerQueue.summary()
                + " damagePlan=" + recent[0].summary()
                + " windowAcquire=" + recent[1].summary()
                + " windowLock=" + recent[2].summary()
                + " pixelConvertCopy=" + recent[3].summary()
                + " windowPost=" + recent[4].summary()
                + " leaseAcquire=" + recent[5].summary()
                + " nativePresentation=" + recent[6].summary()
                + " leaseAgeAtPostReturn=" + recent[7].summary()
                + " postReturnInterval=" + recent[8].summary()
                + " lastPostOutputRevision=" + lastPostOutput + " actualPresentedFps=unavailable";
    }

    private String stageReport() {
        long requested = stages.get(5), expanded = stages.get(6);
        double ratio = requested == 0 ? -1 : (double) expanded / requested;
        return " surfaceExpansionRatio=" + ratio + " surfaceStageSamples=" + stageSamples.get()
                + " surfaceDamagePlanNs=" + stages.get(0)
                + " surfaceWindowAcquireNs=" + stages.get(1)
                + " surfaceWindowLockNs=" + stages.get(2)
                + " surfaceConvertCopyNs=" + stages.get(3)
                + " surfaceWindowPostNs=" + stages.get(4)
                + " surfaceRequestedDamagePixels=" + requested
                + " surfaceExpandedDamagePixels=" + expanded;
    }

    private static String pipelineEvidence(FramebufferState geometry, FramePipelineProgress pipeline, long now) {
        var p = pipeline.snapshot(now);
        if (p.generation() != geometry.generation()) return " pipelineSample=stale";
        return " pipelineSample=current outputRevision=" + p.outputGeneration()
                + " pixelCommitSequence=" + p.nativePixelCommitSourceSequence()
                + " pixelCommitFrameSequence=" + p.nativePixelCommitFrameSequence()
                + " pixelCommitDecodedAtNs=" + p.nativePixelCommitDecodedNs()
                + " pixelCommitAtNs=" + p.nativePixelCommitNs()
                + " lastPixelDecodeAgeMs=" + p.ageMs(p.lastValidPixelDecodeNs())
                + " pixelCommitAgeMs=" + p.ageMs(p.nativePixelCommitNs())
                + " logicalDrawAgeMs=" + p.ageMs(p.lastDrawnNs())
                + " pendingPixelAgeMs=" + p.ageMs(p.pendingPixelsSinceNs())
                + " pendingPixelCount=" + p.pendingDirtyPixels();
    }

    void legacyCapture() { legacyCapture.incrementAndGet(); }

    void report(DesktopEvents listener, FramebufferState geometry, FramePipelineProgress pipeline, long epoch, boolean finalReport) {
        long now = System.nanoTime();
        if (!finalReport && now < nextReport) return;
        nextReport = now + TimeUnit.SECONDS.toNanos(2);
        int[] java = geometry.pixels();
        long javaBytes = java == null ? 0 : (long) java.length * Integer.BYTES;
        listener.onDiagnostic(LogLevel.INFO, "NATIVE_PLANE", "pixelBackend=NATIVE canonicalOwner=NATIVE"
                + " schemaVersion=1 transportEpoch=" + epoch + " frameGeneration=" + geometry.generation()
                + " sampledAtNs=" + now + " counterScope=transport finalReport=" + finalReport
                + " javaCanonicalBytes=" + javaBytes + " nativeTransactions=" + transactions
                + " nativeCommittedVersions=" + commits + " nativeAbortedUpdates=" + aborted
                + versionReport()
                + " nativeNoDamageSkipped=" + noDamageSkipped
                + " nativeMvsPackets=" + mvsPackets + " nativeAffectedPixels=" + affectedPixels
                + " nativeLeaseAcquired=" + acquired.get() + " nativeLeaseRejected=" + rejected.get()
                + " nativeLeaseApplied=" + applied.get() + " nativeLeaseFailed=" + failedApply.get()
                + " nativeDeliveryBytes=" + deliveryBytes.get() + " nativePublicationWaitNs=" + publicationWait.get()
                + " nativePublicationHeldNs=" + publicationHeld.get() + " nativeReservedBytes=" + reserved
                + " nativePeakBytes=" + peakReserved + " legacyCaptureAttempts=" + legacyCapture.get()
                + " surfacePosts=" + surfacePosts.get() + " surfaceUploadBytes=" + surfaceBytes.get()
                + " surfacePeakLockedBufferBytes=" + surfacePeakBuffer.get() + " surfaceLockCopyPostNs=" + surfaceNs.get()
                + " surfaceFailures=" + surfaceFailures.get() + " surfaceUnchanged=" + surfaceUnchanged.get()
                + " surfacePostNs=" + surfacePostNs.get() + " surfaceUnchangedNs=" + surfaceUnchangedNs.get()
                + " surfaceFailedNs=" + surfaceFailedNs.get() + stageReport() + latencyReport()
                + lifecycleReport() + rateReport(now) + gpuReport(now) + pipelineEvidence(geometry, pipeline, now));
        soak.report(listener, pipeline.snapshot(now), now, finalReport, surfacePosts.get(), commits,
                noDamageSkipped, surfaceBytes.get(), surfaceFailures.get(), peakReserved, peakOutstanding.get(),
                recent[6], recent[8], gpu);
        listener.onDiagnostic(LogLevel.INFO, "INPUT_FEEDBACK", "schemaVersion=1 transportEpoch=" + epoch
                + " frameGeneration=" + geometry.generation() + " sampledAtNs=" + now + " " + pipeline.inputFeedbackSummary());
    }
}
