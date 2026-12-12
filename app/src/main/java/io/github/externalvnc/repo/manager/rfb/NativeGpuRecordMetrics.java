package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.GpuPresentationTiming;

/** Bounded ABI-9 record attribution, only for validated changed proofs. */
final class NativeGpuRecordMetrics {
    private final NativeLatencySamples[] stages = new NativeLatencySamples[6];

    NativeGpuRecordMetrics() {
        for (int i = 0; i < stages.length; i++) stages[i] = new NativeLatencySamples();
    }

    void record(long[] values) {
        for (int i = 0; i < stages.length; i++)
            stages[i].record(values[GpuPresentationTiming.RECORD_RESET + i]);
    }

    String report() {
        return " gpuRecordResetHost=" + stages[0].summary()
                + " gpuRecordBeginHost=" + stages[1].summary()
                + " gpuRecordTransferHost=" + stages[2].summary()
                + " gpuRecordDrawHost=" + stages[3].summary()
                + " gpuRecordEndHost=" + stages[4].summary()
                + " gpuRecordThreadCpu=" + stages[5].summary();
    }
}
