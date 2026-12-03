package io.github.externalvnc.common;

/**
 * Immutable snapshot of Apple ARD MVS (encoding 1011) transport-scoped metrics and state.
 * Distinguishes protocol tile cache references from local rendered-pixel cache hits/misses.
 */
public record MvsStats(String phase, long rxBytes, long quantUpdates, long fullUpdates,
                       long partialUpdates, long decodedTiles, long changedTiles,
                       long dctTiles, long cacheRefs, long renderCacheHits,
                       long renderCacheMisses, long invalidCacheRefs, long baselineMissing,
                       int populatedCacheSlots, int baselineSlabCount, int quantGeneration,
                       long estimatedMemoryBytes, long decodeP50Ms, long decodeP95Ms) {

    public boolean hasActivity() {
        return rxBytes > 0 || quantUpdates > 0 || fullUpdates > 0 || partialUpdates > 0;
    }

    /** Local rendered-pixel cache hit rate in [0.0, 1.0], or NaN if no cache lookups occurred. */
    public double renderCacheHitRate() {
        long total = renderCacheHits + renderCacheMisses;
        return total > 0 ? (double) renderCacheHits / total : Double.NaN;
    }

    public MvsStats withDecodeLatency(long p50Ms, long p95Ms) {
        return new MvsStats(phase, rxBytes, quantUpdates, fullUpdates, partialUpdates,
                decodedTiles, changedTiles, dctTiles, cacheRefs, renderCacheHits,
                renderCacheMisses, invalidCacheRefs, baselineMissing, populatedCacheSlots,
                baselineSlabCount, quantGeneration, estimatedMemoryBytes, p50Ms, p95Ms);
    }
}
