package io.github.externalvnc.service;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FramePerformance.Bottleneck;
import io.github.externalvnc.common.AdaptiveRateDecision;
import io.github.externalvnc.common.AdaptiveRateDecision.Axis;
import io.github.externalvnc.common.AdaptiveRateDecision.Result;
import io.github.externalvnc.common.AdaptiveRateDecision.Restriction;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.QualityAdjustmentReason;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.domain.AdaptiveFrameRate;
import io.github.externalvnc.domain.AdaptiveFrameRate.Adjustment;
import io.github.externalvnc.domain.AdaptiveFrameRate.Costs;
import io.github.externalvnc.domain.AdaptiveFrameRate.Effect;
import io.github.externalvnc.domain.AdaptiveFrameRate.InputDemand;
import io.github.externalvnc.domain.AdaptivePressurePolicy;
import io.github.externalvnc.domain.NativePresentationCapacity;
import io.github.externalvnc.domain.AdaptivePressurePolicy.Assessment;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;

/** Evaluates independent presentation and standard-RFB request budgets from the last complete window. */
final class SessionFrameRates {
    record Limits(int presentation, int request, int requestBudget, int outputCap) {
        Limits(int presentation, int request, int requestBudget) { this(presentation, request, requestBudget, 0); }
        int presentationBudget() { return outputCap > 0 ? Math.min(presentation, outputCap) : presentation; }
    }

    record Observation(long number, long startedAtNs, boolean allowProbe, Bottleneck localDriver, Bottleneck requestDriver,
                       AdaptiveFrameRate.Window local, AdaptiveFrameRate.Window request) {
        static Observation from(SessionMetrics.ControlWindow window, FramePipelineProgress.Snapshot pipeline,
                                       Assessment pressure) {
            var local = driver(pressure, true);
            var request = driver(pressure, false);
            long pending = AdaptivePressurePolicy.presentationOverdueMs(pipeline);
            return new Observation(window.number(), window.startedAtNs(), pressure.level() == TrafficPressure.Level.NORMAL,
                    local, request, localObservation(window, local, pending, NativePresentationCapacity.proven(window.rates(), window.stages(), pipeline)), requestObservation(window, request));
        }

        private static Bottleneck driver(Assessment pressure, boolean local) {
            for (Bottleneck bottleneck : pressure.evidence()) {
                boolean presentationCost = switch (bottleneck) {
                    case FRAMEBUFFER_LOCK, COPY_PRESSURE, UI_APPLY_PRESSURE, DRAW_PRESSURE, NATIVE_PRESENTATION_PRESSURE -> true;
                    default -> false;
                };
                if (local && presentationCost) return bottleneck;
                if (!local && pressure.request() && !presentationCost) return bottleneck;
            }
            return Bottleneck.UNKNOWN;
        }

        private static AdaptiveFrameRate.Window localObservation(SessionMetrics.ControlWindow window, Bottleneck driver,
                                                                  long pending, boolean nativeCapacity) {
            var sample = window.rates();
            var performance = window.stages();
            long drawing = Math.max(Math.max(sample.applyP95Ms(), performance.drawP95Ms()),
                    Math.max(performance.copyP95Ms(), performance.planP95Ms()));
            return new AdaptiveFrameRate.Window(sample.receiveFps(), sample.drawFps(), workPerUpdate(window),
                    drawing, Math.max(performance.uiQueueP95Ms(), pending),
                    sample.inputWaitP95Ms(), driver != Bottleneck.UNKNOWN,
                    new AdaptiveFrameRate.Load(performance.copyBytes(), -1, -1, performance.applyWorkNs()),
                    performance.decodeToDrawP95Ms(), performance.captureWaitP95Ms(), window.startedAtNs(),
                    costs(window, pending), nativeCapacity);
        }

        private static AdaptiveFrameRate.Window requestObservation(SessionMetrics.ControlWindow window, Bottleneck driver) {
            var rates = window.rates();
            var timing = window.stages();
            float requested = rates.requests() * 1e9f / rates.elapsedNs();
            return new AdaptiveFrameRate.Window(rates.receiveFps(), rates.receiveFps(), workPerUpdate(window),
                    timing.decodeP95Ms(), timing.payloadP95Ms(), rates.inputWaitP95Ms(), driver != Bottleneck.UNKNOWN,
                    new AdaptiveFrameRate.Load(-1, rates.rxBytes(), requested),
                    timing.decodeToDrawP95Ms(), timing.readerWaitP95Ms(), window.startedAtNs(), costs(window, -1));
        }

        private static Costs costs(SessionMetrics.ControlWindow window, long overdueMs) {
            var t = window.stages();
            var rates = window.rates();
            long lock = Math.max(Math.max(t.readerWaitP95Ms(), t.captureWaitP95Ms()), t.captureHeldP95Ms());
            var pixels = t.pixels();
            long apply = Math.max(Math.max(rates.applyP95Ms(), t.drawP95Ms()), Math.max(t.uiQueueP95Ms(), overdueMs));
            return new Costs(inputDemand(rates), lock, pixels.lockMisses(), Math.max(t.copyP95Ms(), t.planP95Ms()),
                    pixels.allocatedBytes(), Math.round(pixels.amplification() * 1000), apply,
                    t.drawP95Ms(), t.decodeP95Ms(), t.payloadP95Ms(), Math.max(rates.inputWaitP95Ms(), rates.sendP90Ms()));
        }

        private static InputDemand inputDemand(SessionMetrics.Sample rates) {
            if (rates.inputWaitP95Ms() >= 0) return InputDemand.MEASURED;
            return rates.inputCount() == 0 && rates.inputDepth() == 0 && rates.inputPeak() == 0
                    ? InputDemand.NONE : InputDemand.UNKNOWN;
        }

        private static long workPerUpdate(SessionMetrics.ControlWindow window) {
            return window.rates().received() == 0 ? 0 : window.stages().decodedPixels() / window.rates().received();
        }
    }

    @FunctionalInterface interface AdjustmentConsumer {
        boolean apply(boolean presentation, AdaptiveFrameRate.Adjustment change);
    }

    record UserChange(boolean presentation, boolean request) {
        boolean any() { return presentation || request; }
        int primary(int presentationFps, int requestFps) { return presentation ? presentationFps : requestFps; }
    }

    static UserChange userChange(QualitySettings previous, QualitySettings next) {
        return new UserChange(differentRate(previous, next), differentRate(previous.requestPolicy(), next.requestPolicy()));
    }

    private static boolean differentRate(QualitySettings previous, QualitySettings next) {
        return previous.mode() != next.mode() || previous.fixedFps() != next.fixedFps()
                || previous.maximumFps() != next.maximumFps();
    }

    private AdaptiveFrameRate presentation, request;
    private long lastWindow, nextToken;
    private long framebufferGeneration, outputGeneration;
    private AdaptiveRateDecision decision;
    private Restriction reportedLocal, reportedRequest;

    AdaptiveRateDecision decision() { return decision; }

    void reportChange(AdaptiveRateDecision previous, java.util.function.Consumer<AdaptiveRateDecision> listener) {
        if (decision != null && decision != previous) listener.accept(decision);
    }

    @FunctionalInterface interface RestrictionObserver {
        void changed(Axis axis, Restriction previous, Restriction current);
    }

    void reportRestrictions(RestrictionObserver listener) {
        if (presentation == null) return;
        var local = presentation.restriction();
        var remote = request.restriction();
        if (local != reportedLocal) listener.changed(Axis.PRESENTATION, reportedLocal, local);
        if (remote != reportedRequest) listener.changed(Axis.REQUEST, reportedRequest, remote);
        reportedLocal = local;
        reportedRequest = remote;
    }

    void reset(QualitySettings quality, long lastWindow) {
        reset(quality, lastWindow, true);
    }

    QualitySettings reset(QualitySettings quality, long lastWindow, boolean measuredRates) {
        var requestPolicy = quality.requestPolicy();
        presentation = new AdaptiveFrameRate(quality, Reason.LOCAL_RENDER_PRESSURE);
        request = new AdaptiveFrameRate(requestPolicy, Reason.RECEIVE_DECODE_PRESSURE);
        this.lastWindow = lastWindow;
        framebufferGeneration = outputGeneration = -1;
        decision = null;
        return measuredRates ? requestPolicy : quality;
    }

    void evaluate(SessionMetrics metrics, FramePipelineProgress pipeline, long now, boolean enabled,
                  Limits limits, AdjustmentConsumer changes) {
        var window = metrics.controlWindowAfter(lastWindow);
        if (window == null) return;
        var snapshot = pipeline.snapshot(now);
        var assessment = AdaptivePressurePolicy.assess(window.rates(), window.stages(), snapshot, TrafficPressure.initial());
        evaluate(0, Observation.from(window, snapshot, assessment), snapshot, now, enabled, limits, changes);
    }

    boolean verifying() { return presentation != null && (presentation.verifying() || request.verifying()); }

    boolean controlLimited() { return presentation != null && (presentation.limited() || request.limited()); }

    void preferenceChanged(TrafficControlPreferences previous, TrafficControlPreferences current) {
        if (verifying() && decision.budgetToken() > 0 && previous != null
                && previous.softBudgetMbPerMin() != current.softBudgetMbPerMin()) cancel();
    }

    void afterTraffic(long logicalId, Observation window, FramePipelineProgress.Snapshot pipeline,
                      long now, boolean paused, boolean canStart, Limits limits, AdjustmentConsumer changes) {
        updateScope(pipeline);
        if (!matchesScope(logicalId, pipeline)) scopeChanged();
        else if (paused) cancel();
        if (limits == null) return;
        evaluate(logicalId, window, pipeline, now,
                !paused && (verifying() || canStart) && settled(window, pipeline), limits, changes);
    }

    boolean applyBudget(long logicalId, Observation window, FramePipelineProgress.Snapshot pipeline,
                        long now, TrafficAction action, Limits limits, AdjustmentConsumer changes) {
        updateScope(pipeline);
        if (limits == null || limits.request() <= 0 || verifying() || !settled(window, pipeline)) return false;
        var next = request.limitForBudget(limits.request(), action.toFps(), window.request(), now);
        return apply(logicalId, pipeline, Axis.REQUEST, limits.request(), next, action.token(), changes);
    }

    int cancelNetworkProbe(int currentPresentation, int currentRequest, AdjustmentConsumer changes) {
        if (!verifying() || decision == null || decision.result() != Result.VERIFYING) return currentRequest;
        boolean local = decision.axis() == Axis.PRESENTATION;
        int effective = local ? currentPresentation : currentRequest;
        if (effective == decision.effectiveFps()
                && changes.apply(local, new Adjustment(decision.before(), Reason.PROBE_REVERTED, Effect.NONE))) {
            effective = decision.before();
        }
        cancel();
        decision = decision.withResult(Result.CANCELLED, effective);
        return local ? currentRequest : effective;
    }

    void cancel() {
        if (presentation == null) return;
        presentation.cancelObservation();
        request.cancelObservation();
        cancelDecision();
    }

    private void updateScope(FramePipelineProgress.Snapshot pipeline) {
        if (framebufferGeneration == pipeline.generation() && outputGeneration == pipeline.outputGeneration()) return;
        if (framebufferGeneration >= 0) scopeChanged();
        framebufferGeneration = pipeline.generation();
        outputGeneration = pipeline.outputGeneration();
    }

    private void scopeChanged() {
        if (presentation == null) return;
        presentation.scopeChanged();
        request.scopeChanged();
        cancelDecision();
    }

    private void cancelDecision() {
        if (decision != null && decision.result() == Result.VERIFYING)
            decision = decision.withResult(Result.CANCELLED, decision.effectiveFps());
    }

    private boolean matchesScope(long logicalId, FramePipelineProgress.Snapshot pipeline) {
        return !verifying() || decision == null || decision.identity().matchesFull(logicalId, pipeline.epoch(),
                pipeline.generation(), pipeline.outputGeneration());
    }

    private static boolean settled(Observation window, FramePipelineProgress.Snapshot pipeline) {
        return window.startedAtNs() >= Math.max(pipeline.lastCompleteSeedNs(), pipeline.outputChangedNs());
    }

    private void evaluate(long logicalId, Observation window, FramePipelineProgress.Snapshot pipeline, long now,
                  boolean enabled, Limits limits, AdjustmentConsumer changes) {
        lastWindow = window.number();
        if (!enabled) return;
        var local = window.local();
        if (limits.request() > 0 && request.verifying()) {
            if (local.severe() && presentation.canProtect(limits.presentation())) {
                preemptRequest(limits, changes);
            } else {
                evaluateRequest(logicalId, pipeline, now, limits, changes, window);
            }
            return;
        }
        var adjustment = presentation.evaluate(limits.presentation(), limits.outputCap(), local, now,
                window.allowProbe(), window.localDriver());
        boolean adjusted = apply(logicalId, pipeline, Axis.PRESENTATION, limits.presentation(), adjustment, 0, changes);
        if (limits.request() > 0 && !adjusted && !presentation.verifying())
            evaluateRequest(logicalId, pipeline, now, limits, changes, window);
    }

    private void preemptRequest(Limits limits, AdjustmentConsumer changes) {
        request.cancelObservation();
        cancelDecision();
        if (decision == null || decision.budgetToken() <= 0 || limits.request() != decision.effectiveFps()) return;
        var rollback = new Adjustment(decision.before(), Reason.PROBE_REVERTED, Effect.NONE);
        if (changes.apply(false, rollback)) decision = decision.withResult(Result.CANCELLED, rollback.fps());
    }

    private void evaluateRequest(long logicalId, FramePipelineProgress.Snapshot pipeline, long now, Limits limits,
                                 AdjustmentConsumer changes, Observation window) {
        var adjustment = request.evaluate(limits.request(), limits.requestBudget(), window.request(), now,
                window.allowProbe(), window.requestDriver());
        apply(logicalId, pipeline, Axis.REQUEST, limits.request(), adjustment, 0, changes);
    }

    private boolean apply(long logicalId, FramePipelineProgress.Snapshot pipeline, Axis axis, int previous,
                          Adjustment adjustment, long budgetToken, AdjustmentConsumer changes) {
        boolean local = axis == Axis.PRESENTATION;
        var engine = local ? presentation : request;
        boolean sent = changes.apply(local, adjustment);
        if (adjustment.effect() != Effect.NONE && decision != null && decision.axis() == axis) {
            decision = decision.withResult(Result.valueOf(adjustment.effect().name()), sent ? adjustment.fps() : previous,
                    engine.observation());
        } else if (sent) {
            var identity = OperationIdentity.of(logicalId, pipeline.epoch(), pipeline.generation(),
                    pipeline.latestValidFrameSequence(), pipeline.outputGeneration(), ++nextToken,
                    OperationIdentity.OperationType.ADAPTIVE_FPS);
            decision = new AdaptiveRateDecision(identity, axis, previous, adjustment.fps(),
                    QualityAdjustmentReason.valueOf(adjustment.reason().name()), Result.VERIFYING, budgetToken, adjustment.fps(),
                    engine.observation());
        } else if (adjustment.fps() != previous) {
            engine.rejectAdjustment();
            cancelDecision();
        }
        return sent || adjustment.effect() != Effect.NONE;
    }
}
