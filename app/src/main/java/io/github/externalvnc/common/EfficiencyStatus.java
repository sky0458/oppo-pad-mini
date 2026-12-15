package io.github.externalvnc.common;

/** Current local resource policy. Not a change to the negotiated desktop or encoding. */
public record EfficiencyStatus(Thermal thermal, Mode mode, int presentationCap) {
    public enum Thermal { UNKNOWN, NORMAL, LIGHT, MODERATE, SEVERE }
    public enum Mode { MONITOR_ONLY, UNAVAILABLE, READY, HOT, COOLING }
}
