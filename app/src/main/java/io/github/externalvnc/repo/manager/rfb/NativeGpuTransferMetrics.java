package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.GpuPresentationTiming;
import java.util.concurrent.atomic.AtomicLong;

/** ABI-11 API attribution. Only transactions with actual recording calls
 * contribute latency samples; replay is represented by zero calls, not zero time. */
final class NativeGpuTransferMetrics {
    private final NativeLatencySamples[] stages = new NativeLatencySamples[3];
    private final AtomicLong[] calls = new AtomicLong[3];

    NativeGpuTransferMetrics() {
        for (int i = 0; i < stages.length; i++) {
            stages[i] = new NativeLatencySamples();
            calls[i] = new AtomicLong();
        }
    }

    void record(long[] sample) {
        long chunks = sample[GpuPresentationTiming.NATIVE_CHUNKS];
        long hits = sample[GpuPresentationTiming.RECORD_CACHE_HITS];
        long transfer = sample[GpuPresentationTiming.API_TO_TRANSFER_CALLS];
        long copy = sample[GpuPresentationTiming.API_COPY_CALLS];
        long toSample = sample[GpuPresentationTiming.API_TO_SAMPLE_CALLS];
        if (sample[GpuPresentationTiming.API_VALID] != 1 || hits > chunks
                || transfer != chunks - hits || copy != transfer
                || toSample > sample[GpuPresentationTiming.NATIVE_FUSED] || toSample > copy) return;
        for (int i = 0; i < stages.length; i++) {
            long count = sample[GpuPresentationTiming.API_TO_TRANSFER_CALLS + i];
            if (count == 0 && sample[GpuPresentationTiming.API_TO_TRANSFER + i] != 0) return;
        }
        for (int i = 0; i < stages.length; i++) {
            long count = sample[GpuPresentationTiming.API_TO_TRANSFER_CALLS + i];
            if (count > 0) {
                stages[i].record(sample[GpuPresentationTiming.API_TO_TRANSFER + i]);
                calls[i].addAndGet(count);
            }
        }
    }

    String report() {
        return " gpuTransferApiScope=recordedCallsPerTransaction"
                + " gpuApiToTransferHost=" + stages[0].summary() + " gpuApiToTransferCalls=" + calls[0].get()
                + " gpuApiCopyHost=" + stages[1].summary() + " gpuApiCopyCalls=" + calls[1].get()
                + " gpuApiToSampleHost=" + stages[2].summary() + " gpuApiToSampleCalls=" + calls[2].get();
    }
}
