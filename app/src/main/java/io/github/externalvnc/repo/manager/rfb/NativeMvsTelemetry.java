package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession;
import java.util.concurrent.TimeUnit;

/** Socket-reader-owned, transport-scoped counters. Snapshot JNI runs at report cadence, not per tile. */
final class NativeMvsTelemetry {
    private static final String[] FIELDS = {"schemaVersion", "fullUpdates", "partialUpdates", "quantUpdates",
            "decodedTiles", "changedTiles", "dctTiles", "cacheSlots", "cacheRefs", "renderCacheHits",
            "renderCacheMisses", "codecStateBytes", "baselineSlabs", "baselineSlabBytes", "quantGeneration",
            "peakCodecStateBytes", "packetAttempts", "nativePayloadBytes", "decodeFailures", "invalidCacheRefs",
            "fullType0", "fullType1", "fullType2", "fullType3", "fullType4", "fullType5", "fullType6",
            "fullType7", "partialType0", "partialType1", "partialType2", "partialType3"};
    private final long epoch;
    private final NativeMvsProfileTelemetry profile;
    private final long[] snapshot = new long[FIELDS.length];
    private final NativeLatencySamples read = new NativeLatencySamples(), decode = new NativeLatencySamples();
    private final RectangleLatencyBuckets buckets = new RectangleLatencyBuckets();
    private long nextReport, completedWireBytes;

    NativeMvsTelemetry(long epoch) { this.epoch = epoch; profile = new NativeMvsProfileTelemetry(epoch); }

    void record(DecodeResult result) {
        if (result.encodingId() != EncodingId.ARD_MVS) return;
        completedWireBytes += result.payloadBytes();
        read.record(result.readNs());
        decode.record(result.decodeNs());
        buckets.record(result);
    }

    void report(DesktopEvents listener, NativeWireSession wire, long generation, boolean terminal) {
        long now = System.nanoTime();
        if (!terminal && now < nextReport) return;
        nextReport = now + TimeUnit.SECONDS.toNanos(2);
        boolean available = wire.mvsStats(snapshot);
        listener.onDiagnostic(LogLevel.INFO, "NATIVE_MVS", format(available, generation, now, terminal)
                + wire.readerTimingSummary() + buckets.summary());
        profile.report(listener, wire, generation, now, terminal);
    }

    String format(boolean available, long generation, long now, boolean terminal) {
        StringBuilder line = new StringBuilder(768).append("transportEpoch=").append(epoch)
                .append(" frameGeneration=").append(generation).append(" sampledAtNs=").append(now)
                .append(" counterScope=transport finalReport=").append(terminal)
                .append(" statsAvailable=").append(available).append(" completedWireBytes=").append(completedWireBytes)
                .append(" latencyScope=last256SuccessfulRectangles latencyTuple=count/p50us/p95us/p99us")
                .append(" packetRead=").append(read.summary()).append(" jniDecode=").append(decode.summary());
        if (available) for (int i = 0; i < FIELDS.length; i++)
            line.append(' ').append(FIELDS[i]).append('=').append(snapshot[i]);
        return line.append(" entropyNs=unavailable idctNs=unavailable pixelWriteNs=unavailable")
                .append(" threadCpuNs=unavailable baselineMissing=unavailable").toString();
    }
}
