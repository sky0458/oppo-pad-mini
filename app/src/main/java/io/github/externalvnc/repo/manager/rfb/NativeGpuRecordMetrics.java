package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.GpuPresentationTiming;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded record attribution, only for validated changed proofs. */
final class NativeGpuRecordMetrics {
    private final NativeLatencySamples[] stages = new NativeLatencySamples[6];
    private final NativeGpuTransferMetrics transfer = new NativeGpuTransferMetrics();
    private final AtomicLong hits = new AtomicLong(), builds = new AtomicLong();
    private final AtomicLong computeChunks = new AtomicLong(), computeFixedDraws = new AtomicLong();
    private final AtomicLong transferChunks = new AtomicLong();

    NativeGpuRecordMetrics() {
        for (int i = 0; i < stages.length; i++) stages[i] = new NativeLatencySamples();
    }

    void record(long[] values) {
        for (int i = 0; i < stages.length; i++)
            stages[i].record(values[GpuPresentationTiming.RECORD_RESET + i]);
        long h = values[GpuPresentationTiming.RECORD_CACHE_HITS], b = values[GpuPresentationTiming.RECORD_CACHE_BUILDS];
        long chunks = values[GpuPresentationTiming.NATIVE_CHUNKS];
        long compute = values[GpuPresentationTiming.COMPUTE_CHUNKS];
        long fixedDraws = values[GpuPresentationTiming.COMPUTE_FIXED_DRAWS];
        if (compute == chunks && h == 0 && b == 0 && fixedDraws == values[GpuPresentationTiming.NATIVE_FUSED]) {
            computeChunks.addAndGet(compute);
            computeFixedDraws.addAndGet(fixedDraws);
        }
        if (compute == 0 && fixedDraws == 0 && h <= chunks && b <= chunks - h) {
            transferChunks.addAndGet(chunks);
            hits.addAndGet(h);
            builds.addAndGet(b);
            transfer.record(values);
        }
    }

    String report() {
        return " gpuRecordResetHost=" + stages[0].summary()
                + " gpuRecordBeginHost=" + stages[1].summary()
                + " gpuRecordTransferHost=" + stages[2].summary()
                + " gpuRecordDrawHost=" + stages[3].summary()
                + " gpuRecordEndHost=" + stages[4].summary()
                + " gpuRecordThreadCpu=" + stages[5].summary()
                + " gpuComputeChunks=" + computeChunks.get() + " gpuComputeFixedDraws=" + computeFixedDraws.get() + " gpuTransferChunks=" + transferChunks.get() + " gpuRecordCacheHits=" + hits.get() + " gpuRecordCacheBuilds=" + builds.get() + transfer.report();
    }
}
