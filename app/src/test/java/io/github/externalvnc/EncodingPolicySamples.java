package io.github.externalvnc;

import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingStatistics;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Matched observations of five equally sized rectangles per encoding. */
public final class EncodingPolicySamples {
    private EncodingPolicySamples() { }

    public static EncodingStatistics.Entry observation(int id, long bytes, long p95Ms) {
        return new EncodingStatistics.Entry(id, EncodingCapabilities.encodingName(id), 5, 4096,
                bytes, 8192, 500_000L, TimeUnit.MILLISECONDS.toNanos(Math.max(0, p95Ms)) * 5,
                p95Ms, p95Ms, 0, 0.0, 0.0, 0.0);
    }

    public static EncodingStatistics samples(long overallP95Ms, EncodingStatistics.Entry... entries) {
        return new EncodingStatistics(Arrays.asList(entries), entries[0].encodingId(), entries[0].name(),
                false, Double.NaN, Double.NaN, overallP95Ms, overallP95Ms, 4096L, 64L, 0.1f, 0.2f, 0);
    }
}
