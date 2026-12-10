package io.github.externalvnc.common;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Pixel copy measurements paired within each capture, before aggregation into a sampling window. */
public record PixelCopyStats(List<Copy> copies, long writtenPixels, long plannedPixels, long copiedPixels,
                             long pairedCopiedPixels, long decodedTiles, long writtenTiles, long lockMisses,
                             long arrayAllocations, long allocatedBytes, long fullAllocations, long fullReuses,
                             long peakIdleBytes, long peakLeasedBytes, long deferredCaptures,
                             long arrayReuses, long validBufferPixels, long bufferCapacityPixels,
                             Resources resources, long peakReservedBytes, long peakRetiredBytes,
                             long candidatePlans, long plannedPatches, long budgetDeferrals, long replans,
                             long retryWakes, long longestDeferredNs) {
    public enum Cause {
        INITIAL_BASELINE(true, true), RECOVERY_SNAPSHOT(true, true), OUTPUT_REBIND(true, true),
        DAMAGE_COVERAGE_THRESHOLD(true, false), PATCH_COUNT_OVERFLOW(true, false), DAMAGE_BOUNDING_EXPANSION(true, false),
        CONCURRENT_DAMAGE_FALLBACK(true, false),
        EXACT_PATCHES(false, false), MERGED_PATCHES(false, false), BANDS(false, false),
        CONCURRENT_DAMAGE_EXTENSION(false, false);

        private final boolean full, baseline;

        Cause(boolean full, boolean baseline) {
            this.full = full;
            this.baseline = baseline;
        }

        public boolean full() { return full; }
        public boolean baseline() { return baseline; }
    }

    public record Copy(Cause cause, long count, long bytes, long nanos) { }

    public record Resources(long canonicalBytes, long idleBytes, long leasedBytes, long reservedBytes,
                            long retiredBytes, long budgetBytes) {
        static final Resources UNKNOWN = new Resources(-1, -1, -1, -1, -1, -1);
    }

    public PixelCopyStats { copies = List.copyOf(copies); }

    public double amplification() { return writtenPixels == 0 ? -1 : pairedCopiedPixels / (double) writtenPixels; }

    static final class Window {
        private static final Cause[] CAUSES = Cause.values();
        private final long[] counts = new long[CAUSES.length], bytes = counts.clone(), nanos = counts.clone();
        private long written, planned, copied, pairedCopied, decodedTiles, writtenTiles, lockMisses;
        private long arrays, allocated, fullAllocations, fullReuses;
        private long peakIdle, peakLeased, deferredCaptures;
        private long reuses, valid, capacity, peakReserved, peakRetired, resourcesAt = -1;
        private long candidates, patches, budgetDeferrals, replans;
        private long retryWakes, longestDeferredNs;
        private Resources latest = Resources.UNKNOWN;

        void reset() {
            Arrays.fill(counts, 0);
            Arrays.fill(bytes, 0);
            Arrays.fill(nanos, 0);
            written = planned = copied = pairedCopied = decodedTiles = writtenTiles = lockMisses = 0;
            arrays = allocated = fullAllocations = fullReuses = 0;
            peakIdle = peakLeased = deferredCaptures = 0;
            reuses = valid = capacity = peakReserved = peakRetired = 0;
            candidates = patches = budgetDeferrals = replans = 0;
            retryWakes = longestDeferredNs = 0;
            resourcesAt = -1;
            latest = Resources.UNKNOWN;
        }

        void merge(Window other) {
            for (int i = 0; i < counts.length; i++) {
                counts[i] += other.counts[i];
                bytes[i] += other.bytes[i];
                nanos[i] += other.nanos[i];
            }
            written += other.written;
            planned += other.planned;
            copied += other.copied;
            pairedCopied += other.pairedCopied;
            decodedTiles += other.decodedTiles;
            writtenTiles += other.writtenTiles;
            lockMisses += other.lockMisses;
            arrays += other.arrays;
            allocated += other.allocated;
            fullAllocations += other.fullAllocations;
            fullReuses += other.fullReuses;
            peakIdle = Math.max(peakIdle, other.peakIdle);
            peakLeased = Math.max(peakLeased, other.peakLeased);
            deferredCaptures += other.deferredCaptures;
            reuses += other.reuses;
            valid += other.valid;
            capacity += other.capacity;
            candidates += other.candidates;
            patches += other.patches;
            budgetDeferrals += other.budgetDeferrals;
            replans += other.replans;
            retryWakes += other.retryWakes;
            longestDeferredNs = Math.max(longestDeferredNs, other.longestDeferredNs);
            peakReserved = Math.max(peakReserved, other.peakReserved);
            peakRetired = Math.max(peakRetired, other.peakRetired);
            if (other.resourcesAt > resourcesAt) {
                resourcesAt = other.resourcesAt;
                latest = other.latest;
            }
        }

        void capture(Cause cause, long actual, long coverage, long pixels, long elapsedNs) {
            int index = cause.ordinal();
            counts[index]++;
            bytes[index] += pixels * Integer.BYTES;
            nanos[index] += elapsedNs;
            planned += coverage;
            copied += pixels;
            peakLeased = Math.max(peakLeased, pixels * Integer.BYTES);
            if (!cause.baseline() && actual > 0) {
                written += actual;
                pairedCopied += pixels;
            }
        }

        void decodedTiles(int visited, int changed) {
            decodedTiles += visited;
            writtenTiles += changed;
        }

        void lockMissed() { lockMisses++; }

        void captureDeferred() { deferredCaptures++; }

        void budgetDeferred() { budgetDeferrals++; }

        void replanned() { replans++; }

        void retryWake(long deferredNs) {
            retryWakes++;
            longestDeferredNs = Math.max(longestDeferredNs, deferredNs);
        }

        void planned(int candidates, int patches) {
            this.candidates += candidates;
            this.patches += patches;
        }

        void poolIdle(int bytes) { peakIdle = Math.max(peakIdle, bytes); }

        void resources(Resources sample, long at) {
            latest = sample;
            resourcesAt = at;
            peakIdle = Math.max(peakIdle, sample.idleBytes());
            peakLeased = Math.max(peakLeased, sample.leasedBytes());
            peakReserved = Math.max(peakReserved, sample.reservedBytes());
            peakRetired = Math.max(peakRetired, sample.retiredBytes());
        }

        void buffer(int length, int usedPixels, boolean full, boolean reused) {
            valid += usedPixels;
            capacity += length;
            if (reused) {
                reuses++;
                if (full) fullReuses++;
                return;
            }
            arrays++;
            allocated += (long) length * Integer.BYTES;
            if (full) fullAllocations++;
        }

        PixelCopyStats snapshot() {
            var result = new ArrayList<Copy>();
            for (Cause cause : CAUSES) {
                int i = cause.ordinal();
                if (counts[i] != 0) result.add(new Copy(cause, counts[i], bytes[i], nanos[i]));
            }
            return new PixelCopyStats(result, written, planned, copied, pairedCopied, decodedTiles, writtenTiles,
                    lockMisses, arrays, allocated, fullAllocations, fullReuses, peakIdle, peakLeased, deferredCaptures,
                    reuses, valid, capacity, latest, peakReserved, peakRetired, candidates, patches, budgetDeferrals, replans,
                    retryWakes, longestDeferredNs);
        }
    }
}
