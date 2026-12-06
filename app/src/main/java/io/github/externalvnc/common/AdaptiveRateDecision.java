package io.github.externalvnc.common;

/** One applied FPS change, its scope, and the outcome of observing its effect. */
public record AdaptiveRateDecision(OperationIdentity identity, Axis axis, int before, int target,
                                   QualityAdjustmentReason reason, Result result, long budgetToken, int effectiveFps,
                                   Observation observation) {
    public record Observation(FramePerformance.Bottleneck trigger, long beforeCost, long observedCost) {
        public static final Observation UNKNOWN = new Observation(FramePerformance.Bottleneck.UNKNOWN, -1, -1);
    }

    public AdaptiveRateDecision(OperationIdentity identity, Axis axis, int before, int target,
                                QualityAdjustmentReason reason, Result result, long budgetToken, int effectiveFps) {
        this(identity, axis, before, target, reason, result, budgetToken, effectiveFps, Observation.UNKNOWN);
    }
    public record Restriction(Result result, FramePerformance.Bottleneck trigger, int before, int attempted,
                              long sinceNs, long retryAfterNs, long comparableWorkNs) { }

    public enum Axis { PRESENTATION, REQUEST }
    public enum Result {
        VERIFYING, IMPROVED, UNCHANGED, REGRESSED, INSUFFICIENT_EVIDENCE, PROBE_ACCEPTED, PROBE_REVERTED, CANCELLED;

        public TrafficAction.Result trafficResult() {
            return switch (this) {
                case VERIFYING -> TrafficAction.Result.VERIFYING;
                case IMPROVED, PROBE_ACCEPTED -> TrafficAction.Result.EFFECTIVE;
                case UNCHANGED, INSUFFICIENT_EVIDENCE -> TrafficAction.Result.UNCONFIRMED;
                case REGRESSED -> TrafficAction.Result.FAILED;
                case PROBE_REVERTED -> TrafficAction.Result.ROLLED_BACK;
                case CANCELLED -> TrafficAction.Result.CANCELLED;
            };
        }
    }

    public AdaptiveRateDecision withResult(Result outcome, int appliedFps) {
        return withResult(outcome, appliedFps, observation);
    }

    public AdaptiveRateDecision withResult(Result outcome, int appliedFps, Observation evidence) {
        return new AdaptiveRateDecision(identity, axis, before, target, reason, outcome, budgetToken, appliedFps, evidence);
    }
}
