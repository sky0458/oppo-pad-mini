package io.github.externalvnc.repo.manager.rfb;

/** Reader-only evidence from the enclosing protocol message, scoped to its current geometry. */
final class FrameUpdateEvidence {
    record Snapshot(long generation, long pixels, long decodedAtNs, long encodingObservation, boolean mvs, long decodeNs) {
        Snapshot(long generation, long pixels, long decodedAtNs, long encodingObservation) {
            this(generation, pixels, decodedAtNs, encodingObservation, false, 0);
        }

        boolean hasPixels() { return pixels > 0; }
    }

    private long generation;
    private long pixels;
    private long decodedAtNs;
    private long encodingObservation;
    private boolean mvs;
    private long decodeNs;

    // Includes state and unchanged rectangles without counting socket waits.
    void timed(long current, long elapsedNs) {
        geometry(current);
        decodeNs += Math.max(0, elapsedNs);
    }

    void observe(long current, long affected, long decodedAt, long verified) {
        observe(current, affected, decodedAt, verified, false);
    }

    void observe(long current, long affected, long decodedAt, long verified, boolean mvsPixels) {
        geometry(current);
        pixels += affected;
        mvs |= mvsPixels && affected > 0;
        if (affected > 0) decodedAtNs = decodedAt;
        if (verified > 0) encodingObservation = verified;
    }

    Snapshot snapshot(long current) {
        geometry(current);
        return new Snapshot(generation, pixels, decodedAtNs, encodingObservation, mvs, decodeNs);
    }

    private void geometry(long current) {
        if (generation == current) return;
        generation = current;
        pixels = 0;
        decodedAtNs = 0;
        encodingObservation = 0;
        mvs = false;
        decodeNs = 0;
    }
}
