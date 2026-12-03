/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

/**
 * Tracks Apple ARD MVS decoder lifecycle phase and cumulative per-transport counters.
 */
public final class MvsDecoderState {
    public enum Phase {
        WAITING_BASELINE,
        READY,
        DESYNCED,
        CLOSED
    }

    public record Snapshot(Phase phase, long rxBytes, long quantUpdates, long fullUpdates,
                           long partialUpdates, long decodedTiles, long changedTiles,
                           long dctTiles, long cacheRefs, long renderCacheHits,
                           long renderCacheMisses, long invalidCacheRefs, long baselineMissing,
                           int populatedCacheSlots, int baselineSlabCount, int quantGeneration,
                           long estimatedMemoryBytes) { }

    private Phase phase = Phase.WAITING_BASELINE;
    private long rxBytes;
    private long quantUpdates;
    private long fullUpdates;
    private long partialUpdates;
    private long decodedTiles;
    private long changedTiles;
    private long dctTiles;
    private long baselineMissing;

    public Phase phase() { return phase; }

    public void setPhase(Phase next) {
        if (phase != Phase.CLOSED) {
            phase = next;
        }
    }

    public void markClosed() { phase = Phase.CLOSED; }
    public void addRxBytes(long bytes) { rxBytes += Math.max(0L, bytes); }
    public void recordQuantUpdate() { quantUpdates++; }

    public void recordFullUpdate(int tiles, int dctCount) {
        fullUpdates++;
        decodedTiles += tiles;
        changedTiles += tiles;
        dctTiles += dctCount;
        if (phase != Phase.CLOSED) phase = Phase.READY;
    }

    public void recordPartialUpdate(int tiles, int changed, int dctCount) {
        partialUpdates++;
        decodedTiles += tiles;
        changedTiles += changed;
        dctTiles += dctCount;
    }

    public void recordBaselineMissing() { baselineMissing++; }

    public Snapshot snapshot(MvsTileCache cache, MvsTileBaseline baseline,
                             MvsQuantizationTables quant, MvsPacketReader packetReader) {
        long mem = cache.estimatedBytes() + baseline.estimatedBytes() + packetReader.retainedBufferBytes();
        return new Snapshot(
                phase, rxBytes, quantUpdates, fullUpdates, partialUpdates,
                decodedTiles, changedTiles, dctTiles,
                cache.protocolCacheRefs(), cache.renderCacheHits(), cache.renderCacheMisses(),
                cache.invalidCacheRefs(), baselineMissing,
                cache.populatedSlots(), baseline.activeSlabCount(), quant.generation(), mem);
    }
}
