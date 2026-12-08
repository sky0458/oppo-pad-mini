package io.github.externalvnc.repo.manager.rfb;

/** Reader-only evidence from the enclosing protocol message, scoped to its current geometry. */
final class FrameUpdateEvidence {
    record Snapshot(long generation, long pixels, long decodedAtNs, long encodingObservation) {
        boolean hasPixels() { return pixels > 0; }
    }

    private long generation;
    private long pixels;
    private long decodedAtNs;
    private long encodingObservation;

    void observe(long current, long affected, long decodedAt, long verified) {
        geometry(current);
        pixels += affected;
        if (affected > 0) decodedAtNs = decodedAt;
        if (verified > 0) encodingObservation = verified;
    }

    Snapshot snapshot(long current) {
        geometry(current);
        return new Snapshot(generation, pixels, decodedAtNs, encodingObservation);
    }

    private void geometry(long current) {
        if (generation == current) return;
        generation = current;
        pixels = 0;
        decodedAtNs = 0;
        encodingObservation = 0;
    }
}
