package io.github.externalvnc.repo.manager.rfb;

/** Single GPU delivery writer. Publish fresh rings only on an output or geometry change.
 * The reader sorts snapshots, never holding a worker lock during sorting. */
final class NativeGpuCadence {
    private static final long MIB = 1024L * 1024;
    private final long output, generation;
    private final NativeLatencySamples interval = new NativeLatencySamples();
    private final NativeLatencySamples small = new NativeLatencySamples();
    private final NativeLatencySamples medium = new NativeLatencySamples();
    private final NativeLatencySamples large = new NativeLatencySamples();
    private long previousNs;
    private boolean started;

    NativeGpuCadence(long output, long generation) {
        this.output = output;
        this.generation = generation;
    }

    boolean matches(long revision, long geometry) {
        return output == revision && generation == geometry;
    }

    long changed(long now, long bytes, long computeFillNs) {
        long gap = started ? now - previousNs : -1;
        if (gap >= 0) interval.record(gap);
        previousNs = now;
        started = true;
        if (computeFillNs < 0 || bytes > 32 * MIB) return gap;
        NativeLatencySamples bucket = bytes < 4 * MIB ? small : bytes < 16 * MIB ? medium : large;
        bucket.record(computeFillNs);
        return gap;
    }

    String report() {
        return " gpuCadenceRevision=" + output + " gpuCadenceGeneration=" + generation
                + " gpuCadenceScope=last256AcceptedChangesPerMetric"
                + " gpuAcceptedInterval=" + interval.summary()
                + " gpuComputeFillUnder4MiB=" + small.summary()
                + " gpuComputeFill4To16MiB=" + medium.summary()
                + " gpuComputeFill16To32MiB=" + large.summary();
    }
}
