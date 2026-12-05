package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AdaptiveRateDecision.Result;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.domain.AdaptiveFrameRate.Adjustment;
import io.github.externalvnc.domain.AdaptiveFrameRate.Effect;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class SessionFrameRatesTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);

    @Test public void requestVerificationProtectsAgainstAConcurrentPresentationAdjustment() {
        var h = new Harness(30);
        for (int i = 0; i < 4; i++) h.window(true, 125, 0, 3, 0);
        assertEquals(30, h.presentationFps);
        assertEquals(20, h.requestFps);
        assertEquals(List.of(Reason.RECEIVE_DECODE_PRESSURE), h.adjustments);

        for (int i = 0; i < 4; i++) h.window(true, 2, 0, 37, h.now.get() - SECOND);
        assertEquals(30, h.presentationFps);
        assertEquals(20, h.requestFps);
        assertTrue(h.effects.contains(Effect.IMPROVED));

        for (int i = 0; i < 4; i++) h.window(true, 2, 0, 37, h.now.get() - SECOND);
        assertEquals(20, h.presentationFps);
        assertEquals(List.of(Reason.RECEIVE_DECODE_PRESSURE, Reason.LOCAL_RENDER_PRESSURE), h.adjustments);
    }

    @Test public void measuredPayloadWaitReducesOnlyStandardRequestsWhenRenderingIsHealthy() {
        var h = new Harness(30);
        for (int i = 0; i < 4; i++) h.window(true, 2, 125, 3, 0);
        assertEquals(30, h.presentationFps);
        assertEquals(20, h.requestFps);
        assertEquals(List.of(Reason.RECEIVE_DECODE_PRESSURE), h.adjustments);
    }

    @Test public void applePushUsesOnlyPresentationAndIgnoresPlannedAndPausedWork() {
        var h = new Harness(0);
        h.window(true, -1, -1, -1, 0);
        for (int i = 0; i < 4; i++) h.window(true, 175, 125, 2, h.now.get() + 3 * SECOND);
        assertTrue(h.adjustments.isEmpty());
        for (int i = 0; i < 4; i++) h.window(false, 175, 125, 30, h.now.get());
        assertTrue(h.adjustments.isEmpty());
        h.evaluate(true); // The paused window has already been considered.
        assertTrue(h.adjustments.isEmpty());

        for (int i = 0; i < 3; i++) h.window(true, 175, 125, 2, h.now.get());
        assertEquals(List.of(Reason.LOCAL_RENDER_PRESSURE), h.adjustments);
        assertEquals(20, h.presentationFps);
        for (int i = 0; i < 4; i++) h.window(true, 175, 125, 2, 0);
        assertTrue(h.effects.contains(Effect.IMPROVED));
        assertEquals(0, h.requestFps);
    }

    @Test public void userChangesAffectOnlyTheSelectedAxisAndKeepItsRecordedPreviousRate() {
        var previous = QualitySettings.DEFAULT;
        assertFalse(SessionFrameRates.userChange(previous, previous).any());

        var presentationOnly = SessionFrameRates.userChange(previous, previous.withPresentationRate(10, 0));
        assertTrue(presentationOnly.presentation());
        assertFalse(presentationOnly.request());
        assertEquals(10, presentationOnly.primary(10, 30));

        var requestOnly = SessionFrameRates.userChange(previous, previous.withRequestRate(0, 20));
        assertFalse(requestOnly.presentation());
        assertTrue(requestOnly.request());
        assertEquals(20, requestOnly.primary(30, 20));

        var both = SessionFrameRates.userChange(previous, previous.withMode(QualityMode.BALANCED));
        assertTrue(both.presentation());
        assertTrue(both.request());
        assertTrue(both.any());
    }

    @Test public void outputTransitionCancelsAnActiveMeasurementAndIgnoresItsOldWindow() {
        assertFalse(new SessionFrameRates().verifying());
        var h = new Harness(30);
        for (int i = 0; i < 4; i++) h.window(true, 125, 0, 3, 0);
        assertTrue(h.rates.verifying());
        var window = h.metrics.controlWindowAfter(0);
        h.pipeline.recordOutputState(FramePipelineProgress.OutputType.HDMI, 2, true, false, h.now.get());
        var pipeline = h.pipeline.snapshot();
        var assessment = io.github.externalvnc.domain.AdaptivePressurePolicy.assess(window.rates(), window.stages(),
                pipeline, io.github.externalvnc.common.TrafficPressure.initial());
        h.rates.afterTraffic(0, window, pipeline, assessment, h.now.get(), false, false,
                new SessionFrameRates.Limits(h.presentationFps, h.requestFps, 0), h::adjust);
        assertFalse(h.rates.verifying());
        assertEquals(1, h.adjustments.size());
    }

    @Test public void recoveryCancelsTheInFlightRateMeasurementWithNoVisibleOutput() {
        var h = new Harness(30);
        for (int i = 0; i < 4; i++) h.window(true, 125, 0, 3, 0);
        assertEquals(Result.VERIFYING, h.rates.decision().result());
        h.rates.afterTraffic(0, h.metrics.controlWindowAfter(0), h.pipeline.snapshot(), null, h.now.get(),
                true, false, null, h::adjust);
        assertEquals(Result.CANCELLED, h.rates.decision().result());
        assertFalse(h.rates.verifying());
        assertEquals(1, h.adjustments.size());
    }

    @Test public void softBudgetWaitsForVisibleSettledStandardOutputAndAnUnoccupiedController() {
        var h = new Harness(30);
        h.window(false, 2, 0, 3, 0);
        var window = h.metrics.controlWindowAfter(0);
        var pipeline = h.pipeline.snapshot();
        var action = new TrafficAction(1, TrafficAction.Kind.ADJUST_FPS, TrafficAction.Result.PENDING, "soft_budget",
                30, 20, null, null, h.now.get());
        var apple = new SessionFrameRates.Limits(30, 0, 20);
        var standard = new SessionFrameRates.Limits(30, 30, 20);
        assertFalse(h.rates.applyBudget(1, window, pipeline, h.now.get(), action, null, h::adjust));
        assertFalse(h.rates.applyBudget(1, window, pipeline, h.now.get(), action, apple, h::adjust));

        h.pipeline.recordOutputState(FramePipelineProgress.OutputType.HDMI, 2, true, false, h.now.get());
        assertFalse(h.rates.applyBudget(1, window, h.pipeline.snapshot(), h.now.get(), action, standard, h::adjust));
        assertTrue(h.adjustments.isEmpty());
        h.window(false, 2, 0, 3, 0);

        window = h.metrics.controlWindowAfter(window.number());
        assertTrue(h.rates.applyBudget(1, window, h.pipeline.snapshot(), h.now.get(), action, standard, h::adjust));
        assertFalse(h.rates.applyBudget(1, window, h.pipeline.snapshot(), h.now.get(), action, standard, h::adjust));
        assertEquals(20, h.requestFps);
        assertEquals(1, h.rates.decision().budgetToken());
    }

    private static final class Harness {
        final AtomicLong now = new AtomicLong(SECOND);
        final SessionMetrics metrics = new SessionMetrics(now::get);
        final FramePipelineProgress pipeline = new FramePipelineProgress(1, now::get);
        final SessionFrameRates rates = new SessionFrameRates();
        final List<Reason> adjustments = new ArrayList<>();
        final List<Effect> effects = new ArrayList<>();
        int presentationFps = 30;
        int requestFps;

        Harness(int requestFps) {
            this.requestFps = requestFps;
            pipeline.recordOutputState(FramePipelineProgress.OutputType.PAD, 1, true, false, now.get());
            rates.reset(QualitySettings.DEFAULT, 0);
        }

        void window(boolean enabled, long decode, long payload, long apply, long due) {
            if (decode >= 0) {
                for (int i = 0; i < 80; i++) {
                    metrics.received(2 * MS, 2 * MS, 20);
                    if (requestFps > 0) {
                        metrics.requested(false);
                        metrics.read(200);
                    }
                    metrics.decodedRectangle(0, 100, 200, 200, payload * MS, decode * MS);
                    if (apply >= 0 && i < presentationFps * 2) {
                        metrics.applied(apply * MS);
                        metrics.timings().recordStage(SessionMetrics.Stage.DRAW, 2 * MS);
                    }
                }
            }
            pipeline.recordPresentationDue(due);
            now.addAndGet(2 * SECOND);
            evaluate(enabled);
        }

        void evaluate(boolean enabled) {
            rates.evaluate(metrics, pipeline, now.get(), enabled,
                    new SessionFrameRates.Limits(presentationFps, requestFps, 30), this::adjust);
        }

        boolean adjust(boolean local, Adjustment change) {
            effects.add(change.effect());
            if (change.fps() == (local ? presentationFps : requestFps)) return false;
            if (local) presentationFps = change.fps();
            else requestFps = change.fps();
            adjustments.add(change.reason());
            return true;
        }
    }
}
