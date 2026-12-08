package io.github.externalvnc.service;

import java.util.concurrent.TimeUnit;

/** Per-output bounded retry budget for explicit NativeWindow rejection.
 * Positive values schedule a fresh capture; -1 signals exhaustion exactly once.
 * Never owns a FrameDelivery, Surface, timer, or executor task. */
final class NativePostRetry {
    private static final int MAX_RETRIES = 3;
    private long generation, revision;
    private int failures;

    synchronized long rejected(long nextGeneration, long nextRevision) {
        select(nextGeneration, nextRevision);
        if (failures > MAX_RETRIES) return 0;
        if (failures == MAX_RETRIES) {
            failures++;
            return -1;
        }
        return TimeUnit.MILLISECONDS.toNanos(50L << failures++);
    }

    synchronized void acknowledged(long nextGeneration, long nextRevision) {
        select(nextGeneration, nextRevision);
        failures = 0;
    }

    private void select(long nextGeneration, long nextRevision) {
        if (generation == nextGeneration && revision == nextRevision) return;
        generation = nextGeneration;
        revision = nextRevision;
        failures = 0;
    }
}
