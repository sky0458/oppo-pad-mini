package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeEffect;

/** Reader-owned successful MVS rectangle latency, partitioned by actual
 * logical tile count. Quant/state packets never dilute dense decode tails. */
final class RectangleLatencyBuckets {
    private static final String[] LABELS = {"state", "small", "medium", "large"};
    private final NativeLatencySamples[] read = new NativeLatencySamples[LABELS.length];
    private final NativeLatencySamples[] decode = new NativeLatencySamples[LABELS.length];
    private final long[] counts = new long[LABELS.length];

    RectangleLatencyBuckets() {
        for (int i = 0; i < LABELS.length; i++) {
            read[i] = new NativeLatencySamples();
            decode[i] = new NativeLatencySamples();
        }
    }

    void record(DecodeResult result) {
        int i = bucket(result);
        counts[i]++;
        read[i].record(result.readNs());
        decode[i].record(result.decodeNs());
    }

    private static int bucket(DecodeResult result) {
        if (result.effect() == DecodeEffect.STATE_UPDATE) return 0;
        int tiles = result.tilesDecoded();
        if (tiles <= 512) return 1;
        return tiles <= 4096 ? 2 : 3;
    }

    String summary() {
        var line = new StringBuilder(280).append(" rectangleLatencyV=1 rectangleLatencyScope=last256PerSize");
        for (int i = 0; i < LABELS.length; i++) {
            line.append(' ').append(LABELS[i]).append("Rectangles=").append(counts[i])
                    .append(' ').append(LABELS[i]).append("Read=").append(read[i].summary())
                    .append(' ').append(LABELS[i]).append("Decode=").append(decode[i].summary());
        }
        return line.toString();
    }
}
