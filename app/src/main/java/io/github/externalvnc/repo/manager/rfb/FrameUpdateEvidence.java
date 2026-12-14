package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;

/** Reader-only evidence from the enclosing protocol message, scoped to its current geometry. */
final class FrameUpdateEvidence {
    record Band(int top, int bottom) { }

    record Snapshot(long generation, long pixels, long decodedAtNs, long encodingObservation, boolean mvs,
                    long decodeNs, Band band) {
        Snapshot(long generation, long pixels, long decodedAtNs, long encodingObservation) {
            this(generation, pixels, decodedAtNs, encodingObservation, false, 0, null);
        }

        boolean hasPixels() { return pixels > 0; }
    }

    private long generation;
    private long pixels;
    private long decodedAtNs;
    private long encodingObservation;
    private boolean mvs;
    private long decodeNs;
    private Band band;
    private boolean bandEligible = true;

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

    void observe(long current, DecodeResult rect, int frameWidth, long decodedAt, long verified, boolean mvsPixels) {
        observe(current, rect.pixelCount(), decodedAt, verified, mvsPixels);
        if (!rect.updatesPixels() || !bandEligible) return;
        if (rect.x() != 0 || rect.width() != frameWidth || rect.pixelCount() != (long) rect.width() * rect.height()
                || (band != null && band.bottom() != rect.y())) {
            bandEligible = false;
            band = null;
        } else {
            band = new Band(band == null ? rect.y() : band.top(), rect.y() + rect.height());
        }
    }

    Snapshot snapshot(long current) {
        geometry(current);
        return new Snapshot(generation, pixels, decodedAtNs, encodingObservation, mvs, decodeNs, band);
    }

    private void geometry(long current) {
        if (generation == current) return;
        generation = current;
        pixels = 0;
        decodedAtNs = 0;
        encodingObservation = 0;
        mvs = false;
        decodeNs = 0;
        band = null;
        bandEligible = true;
    }
}
