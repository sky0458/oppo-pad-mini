package io.github.externalvnc.service;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.domain.AdaptiveFrameRate;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import java.util.concurrent.TimeUnit;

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
        long window = metrics.completedWindows();
        if (window <= lastWindow) return;
        lastWindow = window;
        if (!enabled) return;
        SessionMetrics.Sample sample = metrics.snapshot(true);
        SessionMetrics.Performance performance = metrics.timings().snapshot(true);
        long workPerUpdate = sample.received() == 0 ? 0 : performance.decodedPixels() / sample.received();
        if (limits.request() > 0 && request.verifying()) {
            evaluateRequest(now, limits, changes, sample, performance, workPerUpdate);
            return;
        }
        long due = pipeline.snapshot(now).presentationDueNs();
        boolean late = due > 0 && now - due > TimeUnit.MILLISECONDS.toNanos(100);
        long drawing = Math.max(sample.applyP95Ms(), performance.drawP95Ms());
        boolean uiPressure = drawing >= 25 || performance.uiQueueP95Ms() >= 34 || late;
        var local = new AdaptiveFrameRate.Window(sample.receiveFps(), sample.applyFps(), workPerUpdate,
                drawing, performance.uiQueueP95Ms(), sample.inputWaitP95Ms(), uiPressure);
        boolean adjusted = changes.apply(true, presentation.evaluate(limits.presentation(), 0, local, now));
        if (limits.request() > 0 && !adjusted && !presentation.verifying())
            evaluateRequest(now, limits, changes, sample, performance, workPerUpdate);
    }

    private void evaluateRequest(long now, Limits limits, AdjustmentConsumer changes, SessionMetrics.Sample sample,
                                 SessionMetrics.Performance performance, long workPerUpdate) {
        boolean receivePressure = performance.decodeP95Ms() >= 75 || performance.payloadP95Ms() >= 100;
        var network = new AdaptiveFrameRate.Window(sample.receiveFps(), sample.receiveFps(), workPerUpdate,
                performance.decodeP95Ms(), performance.payloadP95Ms(), sample.inputWaitP95Ms(), receivePressure);
        changes.apply(false, request.evaluate(limits.request(), limits.requestBudget(), network, now));
    }
}
