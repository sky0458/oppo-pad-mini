package io.github.externalvnc.common;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Bounded-window per-encoding statistics and cumulative RFB application-layer byte accounting.
 * Application-layer RFB bytes exclude TCP/IP headers, retransmissions and VPN/Tailscale framing.
 */
public final class EncodingStatistics {
    public static final int NONE = Integer.MIN_VALUE;

    public record Entry(int encodingId, String name, long rectangleCount, long pixelCount,
                        long payloadBytes, long rawReferenceBytes, long readTimeNs, long decodeTimeNs,
                        long decodeP50Ms, long decodeP95Ms, long decodeErrors,
                        double byteShare, double pixelShare, double decodeTimeShare) {
        public boolean comparableCompression() {
            return encodingId != EncodingCapabilities.ENCODING_COPY_RECT
                    && encodingId != EncodingCapabilities.ENCODING_ARD_MVS
                    && rawReferenceBytes > 0 && payloadBytes > 0;
        }

        public double compressionRatio() {
            return comparableCompression() ? (double) rawReferenceBytes / payloadBytes : Double.NaN;
        }

        public double savingsRatio() {
            return comparableCompression() ? 1.0 - (double) payloadBytes / rawReferenceBytes : Double.NaN;
        }

        public double avgDecodeMs() {
            return rectangleCount > 0 ? (decodeTimeNs / 1e6) / rectangleCount : -1.0;
        }
    }

    private final List<Entry> entries;
    private final int activeEncodingId;
    private final String activeEncodingName;
    private final boolean observedArdThousands;
    private final boolean observedArdMvs;
    private final double overallCompressionRatio;
    private final double overallSavingsRatio;
    private final long overallDecodeP50Ms;
    private final long overallDecodeP95Ms;
    private final long totalRfbRxBytes;
    private final long totalRfbTxBytes;
    private final float averageRxMbps;
    private final float peakRxMbps;
    private final int fallbackCount;
    private final MvsStats mvs;

    public EncodingStatistics(List<Entry> entries, int activeEncodingId, String activeEncodingName,
                              boolean observedArdThousands, double overallCompressionRatio,
                              double overallSavingsRatio, long overallDecodeP50Ms, long overallDecodeP95Ms,
                              long totalRfbRxBytes, long totalRfbTxBytes,
                              float averageRxMbps, float peakRxMbps, int fallbackCount) {
        this(entries, activeEncodingId, activeEncodingName, observedArdThousands, false,
                overallCompressionRatio, overallSavingsRatio, overallDecodeP50Ms, overallDecodeP95Ms,
                totalRfbRxBytes, totalRfbTxBytes, averageRxMbps, peakRxMbps, fallbackCount, null);
    }

    public EncodingStatistics(List<Entry> entries, int activeEncodingId, String activeEncodingName,
                              boolean observedArdThousands, boolean observedArdMvs,
                              double overallCompressionRatio, double overallSavingsRatio,
                              long overallDecodeP50Ms, long overallDecodeP95Ms,
                              long totalRfbRxBytes, long totalRfbTxBytes,
                              float averageRxMbps, float peakRxMbps, int fallbackCount,
                              MvsStats mvs) {
        this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
        this.activeEncodingId = activeEncodingId;
        this.activeEncodingName = activeEncodingName;
        this.observedArdThousands = observedArdThousands;
        this.observedArdMvs = observedArdMvs;
        this.overallCompressionRatio = overallCompressionRatio;
        this.overallSavingsRatio = overallSavingsRatio;
        this.overallDecodeP50Ms = overallDecodeP50Ms;
        this.overallDecodeP95Ms = overallDecodeP95Ms;
        this.totalRfbRxBytes = totalRfbRxBytes;
        this.totalRfbTxBytes = totalRfbTxBytes;
        this.averageRxMbps = averageRxMbps;
        this.peakRxMbps = peakRxMbps;
        this.fallbackCount = fallbackCount;
        this.mvs = mvs;
    }

    public List<Entry> entries() { return entries; }
    public int activeEncodingId() { return activeEncodingId; }
    public String activeEncodingName() { return activeEncodingName; }
    public boolean observedArdThousands() { return observedArdThousands; }
    public boolean observedArdMvs() { return observedArdMvs; }
    public double overallCompressionRatio() { return overallCompressionRatio; }
    public double overallSavingsRatio() { return overallSavingsRatio; }
    public long overallDecodeP50Ms() { return overallDecodeP50Ms; }
    public long overallDecodeP95Ms() { return overallDecodeP95Ms; }
    public long totalRfbRxBytes() { return totalRfbRxBytes; }
    public long totalRfbTxBytes() { return totalRfbTxBytes; }
    public float averageRxMbps() { return averageRxMbps; }
    public float peakRxMbps() { return peakRxMbps; }
    public int fallbackCount() { return fallbackCount; }
    public MvsStats mvs() { return mvs; }
    public boolean hasData() { return !entries.isEmpty(); }
}
