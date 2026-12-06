package io.github.externalvnc.common;

/** One applied FPS change, its scope, and the outcome of observing its effect. */
public record AdaptiveRateDecision(OperationIdentity identity, Axis axis, int before, int target,
                                   QualityAdjustmentReason reason, Result result, long budgetToken, int effectiveFps) {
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
        return new AdaptiveRateDecision(identity, axis, before, target, reason, outcome, budgetToken, appliedFps);
    }
}
