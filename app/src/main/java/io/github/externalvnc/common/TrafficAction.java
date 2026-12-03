package io.github.externalvnc.common;

/**
 * Pure-Java representation of a single automatic or user-initiated traffic control action and its
 * observed verification result (FR-08, FR-09, FR-15).
 */
public record TrafficAction(
        long token,
        Kind kind,
        Result result,
        String detail,
        int fromFps,
        int toFps,
        Long displayId,
        EncodingMode targetEncoding,
        long timestampNs) {

    public enum Kind {
        NONE,
        ADJUST_FPS,
        ADJUST_APPLE_PUSH,
        SWITCH_DISPLAY_SCOPE,
        SWITCH_ENCODING,
        SUGGEST_LOWER_RESOLUTION,
        REVERT_LAST,
        SOFT_BUDGET_UNREACHABLE
    }

    public enum Result {
        NONE,
        PENDING,
        VERIFYING,
        EFFECTIVE,
        ROLLED_BACK,
        UNSUPPORTED,
        FAILED,
        CANCELLED
    }

    public TrafficAction {
        kind = kind == null ? Kind.NONE : kind;
        result = result == null ? Result.NONE : result;
        detail = detail == null ? "" : detail;
    }

    public static TrafficAction none() {
        return new TrafficAction(0L, Kind.NONE, Result.NONE, "", 0, 0, null, null, 0L);
    }

    public TrafficAction withResult(Result nextResult, String nextDetail, long nowNs) {
        return new TrafficAction(token, kind, nextResult, nextDetail == null ? detail : nextDetail,
                fromFps, toFps, displayId, targetEncoding, nowNs);
    }

    public boolean isActionable() {
        return kind != Kind.NONE;
    }
}
