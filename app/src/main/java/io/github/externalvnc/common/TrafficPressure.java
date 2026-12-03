package io.github.externalvnc.common;

/**
 * Immutable multi-dimensional transport pressure assessment produced from actual network/rectangle
 * progress, pure decode latency, render queue/apply/draw lag, and input backlog (FR-04).
 */
public record TrafficPressure(
        Type type,
        Level level,
        TrafficPressureReason primaryReason,
        boolean networkStressed,
        boolean decoderStressed,
        boolean renderStressed,
        boolean inputStressed,
        int consecutiveStressedWindows,
        int consecutiveStableWindows,
        boolean degradeConfirmed,
        boolean upgradeReady,
        long evaluatedAtNs) {

    public enum Type {
        NONE,
        UNKNOWN,
        NETWORK_PRESSURE,
        DECODER_PRESSURE,
        RENDER_PRESSURE,
        INPUT_PRESSURE,
        MIXED_PRESSURE
    }

    public enum Level {
        NORMAL,
        LIGHT,
        MODERATE,
        SEVERE,
        CRITICAL;

        public boolean atLeast(Level threshold) {
            return this.ordinal() >= threshold.ordinal();
        }
    }

    public static TrafficPressure initial() {
        return new TrafficPressure(Type.UNKNOWN, Level.NORMAL, TrafficPressureReason.INSUFFICIENT_SAMPLES,
                false, false, false, false, 0, 0, false, false, 0L);
    }

    public boolean isStressed() {
        return level != Level.NORMAL && type != Type.NONE && type != Type.UNKNOWN;
    }
}
