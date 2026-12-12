package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.LogLevel;
import java.util.concurrent.TimeUnit;

/** Low-frequency reader-owned snapshots retained independently of the
 * high-rate performance channel. Counters are transport deltas; visibility
 * is observed at report time, not assumed for the whole elapsed window. */
final class NativeSoakSummary {
    private static final long INTERVAL = TimeUnit.SECONDS.toNanos(30);
    private long previousNs, posts, commits, skipped, bytes, failures;
    private long generation, output, visibilityChanges;
    private boolean visible;
    private final NativeGpuSoakSummary gpuSoak = new NativeGpuSoakSummary();

    void report(DesktopEvents listener, FramePipelineProgress.Snapshot p, long now, boolean terminal,
                long nextPosts, long nextCommits, long nextSkipped, long nextBytes, long nextFailures,
                long peakBytes, long peakLease, NativeLatencySamples present, NativeLatencySamples interval,
                NativeGpuMetrics gpu) {
        if (previousNs != 0 && (p.generation() != generation || p.outputGeneration() != output
                || p.outputVisible() != visible)) visibilityChanges++;
        generation = p.generation();
        output = p.outputGeneration();
        visible = p.outputVisible();
        if (previousNs == 0) {
            remember(now, nextPosts, nextCommits, nextSkipped, nextBytes, nextFailures);
            gpuSoak.prime(gpu);
            return;
        }
        long elapsed = now - previousNs;
        if (!terminal && elapsed < INTERVAL) return;
        if (elapsed <= 0) return;
        long deltaPosts = nextPosts - posts;
        String message = "schemaVersion=1 transportEpoch=" + p.epoch() + " frameGeneration=" + generation
                + " outputRevision=" + output + " sampledAtNs=" + now + " elapsedNs=" + elapsed
                + " finalReport=" + terminal + " visibleAtEnd=" + visible
                + " observedIdentityOrVisibilityChanges=" + visibilityChanges
                + " surfacePostsDelta=" + deltaPosts + " surfacePostFps=" + (deltaPosts * 1e9 / elapsed)
                + " commitsDelta=" + (nextCommits - commits) + " noDamageSkippedDelta=" + (nextSkipped - skipped)
                + " uploadBytesDelta=" + (nextBytes - bytes) + " failuresDelta=" + (nextFailures - failures)
                + " peakNativeBytes=" + peakBytes + " peakLease=" + peakLease
                + " pendingPixelAgeMs=" + p.ageMs(p.pendingPixelsSinceNs())
                + " actualPixelAgeMs=" + p.ageMs(p.lastActualPixelChangeNs())
                + " recentLatencyScope=last256NotWindow"
                + " nativePresentation=" + present.summary() + " postReturnInterval=" + interval.summary()
                + " actualPresentedFps=unavailable" + gpuSoak.report(gpu, elapsed);
        listener.onDiagnostic(LogLevel.INFO, "NATIVE_SOAK", message);
        remember(now, nextPosts, nextCommits, nextSkipped, nextBytes, nextFailures);
        visibilityChanges = 0;
    }

    private void remember(long now, long nextPosts, long nextCommits, long nextSkipped,
                          long nextBytes, long nextFailures) {
        previousNs = now;
        posts = nextPosts;
        commits = nextCommits;
        skipped = nextSkipped;
        bytes = nextBytes;
        failures = nextFailures;
    }
}
