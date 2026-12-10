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
        long timestampNs,
        ApplePushCommand applePushCommand,
        int applePushIntervalMs) {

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
        REJECTED,
        EFFECTIVE,
        ROLLED_BACK,
        UNCONFIRMED,
        UNSUPPORTED,
        FAILED,
        CANCELLED
    }

    /** Strongly typed command for {@link Kind#ADJUST_APPLE_PUSH} eliminating string detail parsing. */
    public enum ApplePushCommand {
        NONE,
        THROTTLED_PUSH,
        REQUEST_PACED,
        REGION
    }

    public TrafficAction(long token, Kind kind, Result result, String detail,
                         int fromFps, int toFps, Long displayId,
                         EncodingMode targetEncoding, long timestampNs) {
        this(token, kind, result, detail, fromFps, toFps, displayId, targetEncoding,
                timestampNs, ApplePushCommand.NONE, 0);
    }

    public TrafficAction {
        kind = kind == null ? Kind.NONE : kind;
        result = result == null ? Result.NONE : result;
        detail = detail == null ? "" : detail;
        applePushCommand = applePushCommand == null ? ApplePushCommand.NONE : applePushCommand;
    }

    public static TrafficAction none() {
        return new TrafficAction(0L, Kind.NONE, Result.NONE, "", 0, 0, null, null, 0L,
                ApplePushCommand.NONE, 0);
    }

    public static TrafficAction applePushThrottle(long token, int intervalMs, int fps, long nowNs) {
        return new TrafficAction(token, Kind.ADJUST_APPLE_PUSH, Result.PENDING,
                "THROTTLED_PUSH:" + intervalMs, fps, fps, null, null, nowNs,
                ApplePushCommand.THROTTLED_PUSH, intervalMs);
    }

    public static TrafficAction applePushRequestPaced(long token, int fps, long nowNs) {
        return new TrafficAction(token, Kind.ADJUST_APPLE_PUSH, Result.PENDING,
                "REQUEST_PACED", fps, fps, null, null, nowNs,
                ApplePushCommand.REQUEST_PACED, 0);
    }

    public TrafficAction withToken(long nextToken, long nowNs) {
        return new TrafficAction(nextToken, kind, result, detail, fromFps, toFps, displayId,
                targetEncoding, nowNs, applePushCommand, applePushIntervalMs);
    }

    public TrafficAction withResult(Result nextResult, String nextDetail, long nowNs) {
        return new TrafficAction(token, kind, nextResult, nextDetail == null ? detail : nextDetail,
                fromFps, toFps, displayId, targetEncoding, nowNs, applePushCommand, applePushIntervalMs);
    }

    public boolean isActionable() {
        return kind != Kind.NONE;
    }
}
