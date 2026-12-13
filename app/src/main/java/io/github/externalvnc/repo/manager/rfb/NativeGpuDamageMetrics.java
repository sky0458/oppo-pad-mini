package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.GpuPresentationTiming;
import java.util.concurrent.atomic.AtomicLong;

/** Cumulative renderer-proof damage, independent of scheduler final acceptance.
 * Source is the conservative union of disjoint clipped tile bounds before
 * coalescing, not a per-pixel changed count. No per-flight allocation. */
final class NativeGpuDamageMetrics {
    private static final long MAX_BYTES = 16_777_216L * Integer.BYTES;
    private final AtomicLong proofs = new AtomicLong(), source = new AtomicLong();
    private final AtomicLong planned = new AtomicLong(), bounding = new AtomicLong(), regions = new AtomicLong();

    void record(long[] sample, long kind) {
        long a = sample[GpuPresentationTiming.DAMAGE_SOURCE];
        long b = sample[GpuPresentationTiming.DAMAGE_PLANNED];
        long c = sample[GpuPresentationTiming.DAMAGE_BOUNDING];
        long count = sample[GpuPresentationTiming.DAMAGE_REGIONS];
        if (kind != 1 && kind != 2 || a <= 0 || a > b || b > c || c > MAX_BYTES
                || ((a | b | c) & 3) != 0 || count <= 0 || count > 32
                || kind == 2 && (a != b || b != c || count != 1)) return;
        source.addAndGet(a);
        planned.addAndGet(b);
        bounding.addAndGet(c);
        regions.addAndGet(count);
        proofs.incrementAndGet();
    }

    String report() {
        return " gpuDamageScope=rendererProofs gpuDamageSourceKind=conservativeDisjointTileBounds"
                + " gpuDamageProofs=" + proofs.get() + " gpuDamageSourceBytes=" + source.get()
                + " gpuDamagePlannedBytes=" + planned.get() + " gpuDamageBoundingBytes=" + bounding.get()
                + " gpuDamageRegions=" + regions.get();
    }
}
