package io.github.externalvnc.controller;

/** One generation's synchronous Surface access, not GPU resource lifetime.
 * Only actual producer calls may hold this reservation; they run without the monitor. */
final class SurfaceOperationGate {
    private volatile boolean sealed;
    private boolean accessing;
    private long longestDrainNs;

    synchronized boolean enter() {
        if (sealed || accessing) return false;
        accessing = true;
        return true;
    }

    synchronized void leave() {
        accessing = false;
        notifyAll();
    }

    boolean isSealed() { return sealed; }

    synchronized void seal() {
        sealed = true;
    }

    /** Android requires no further Surface access after its destruction callback.
     * An interrupt must not make Surface destruction race an already admitted call. */
    synchronized void awaitQuiescent() {
        long started = accessing ? System.nanoTime() : 0;
        boolean interrupted = false;
        while (accessing) {
            try {
                wait();
            } catch (InterruptedException interrupt) {
                interrupted = true;
            }
        }
        if (started != 0) longestDrainNs = Math.max(longestDrainNs, System.nanoTime() - started);
        if (interrupted) Thread.currentThread().interrupt();
    }

    synchronized long drainNs() { return longestDrainNs; }
}
