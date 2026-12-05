package io.github.externalvnc.service;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.domain.AdaptiveFrameRate;
import io.github.externalvnc.domain.AdaptivePressurePolicy;
import io.github.externalvnc.domain.AdaptivePressurePolicy.Assessment;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;

/** Evaluates independent presentation and standard-RFB request budgets from the last complete window. */
final class SessionFrameRates {
    record Limits(int presentation, int request, int requestBudget) { }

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
    private long lastWindow;

    void reset(QualitySettings quality, long lastWindow) {
        presentation = new AdaptiveFrameRate(quality, Reason.LOCAL_RENDER_PRESSURE);
        request = new AdaptiveFrameRate(quality.requestPolicy(), Reason.RECEIVE_DECODE_PRESSURE);
        this.lastWindow = lastWindow;
    }

    void evaluate(SessionMetrics metrics, FramePipelineProgress pipeline, long now, boolean enabled,
                  Limits limits, AdjustmentConsumer changes) {
        var window = metrics.controlWindowAfter(lastWindow);
        if (window == null) return;
        var snapshot = pipeline.snapshot(now);
        evaluate(window, snapshot, AdaptivePressurePolicy.assess(window.rates(), window.stages(),
                snapshot, TrafficPressure.initial()), now, enabled, limits, changes);
    }

    boolean verifying() { return presentation != null && (presentation.verifying() || request.verifying()); }

    void afterTraffic(SessionMetrics.ControlWindow window, FramePipelineProgress.Snapshot pipeline, Assessment pressure,
                      long now, boolean paused, boolean canStart, Limits limits, AdjustmentConsumer changes) {
        if (limits == null) return;
        long settledAt = Math.max(pipeline.lastCompleteSeedNs(), pipeline.outputChangedNs());
        evaluate(window, pipeline, pressure, now,
                !paused && (verifying() || canStart) && window.startedAtNs() >= settledAt, limits, changes);
    }

    void evaluate(SessionMetrics.ControlWindow window, FramePipelineProgress.Snapshot pipeline, Assessment pressure, long now,
                  boolean enabled, Limits limits, AdjustmentConsumer changes) {
        lastWindow = window.number();
        if (!enabled) return;
        SessionMetrics.Sample sample = window.rates();
        SessionMetrics.Performance performance = window.stages();
        long workPerUpdate = sample.received() == 0 ? 0 : performance.decodedPixels() / sample.received();
        if (limits.request() > 0 && request.verifying()) {
            evaluateRequest(now, limits, changes, sample, performance, workPerUpdate, pressure.request());
            return;
        }
        long drawing = Math.max(Math.max(sample.applyP95Ms(), performance.drawP95Ms()), performance.copyP95Ms());
        long pending = AdaptivePressurePolicy.presentationOverdueMs(pipeline);
        var local = new AdaptiveFrameRate.Window(sample.receiveFps(), sample.applyFps(), workPerUpdate,
                drawing, Math.max(performance.uiQueueP95Ms(), pending), sample.inputWaitP95Ms(), pressure.local());
        boolean adjusted = changes.apply(true, presentation.evaluate(limits.presentation(), 0, local, now));
        if (limits.request() > 0 && !adjusted && !presentation.verifying())
            evaluateRequest(now, limits, changes, sample, performance, workPerUpdate, pressure.request());
    }

    private void evaluateRequest(long now, Limits limits, AdjustmentConsumer changes, SessionMetrics.Sample sample,
                                 SessionMetrics.Performance performance, long workPerUpdate, boolean receivePressure) {
        var network = new AdaptiveFrameRate.Window(sample.receiveFps(), sample.receiveFps(), workPerUpdate,
                performance.decodeP95Ms(), performance.payloadP95Ms(), sample.inputWaitP95Ms(), receivePressure);
        changes.apply(false, request.evaluate(limits.request(), limits.requestBudget(), network, now));
    }
}
