package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AdaptiveRateDecision.Result;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.domain.AdaptiveFrameRate.Adjustment;
import io.github.externalvnc.domain.AdaptiveFrameRate.Effect;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import io.github.externalvnc.domain.AdaptivePressurePolicy;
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

        for (int i = 0; i < 6; i++) h.window(true, 2, 0, 37, 0);
        assertEquals(30, h.presentationFps);
        assertEquals(20, h.requestFps);
        assertTrue(h.effects + " " + h.rates.decision(), h.effects.contains(Effect.IMPROVED));

        for (int i = 0; i < 4; i++) h.window(true, 2, 0, 37, 0);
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
        for (int i = 0; i < 7; i++) h.window(true, 175, 125, 2, 0);
        assertTrue(h.effects + " " + h.rates.decision(), h.effects.contains(Effect.IMPROVED));
        assertEquals(0, h.requestFps);
    }

    @Test public void reducedQueueAloneCannotVerifyAnActionTriggeredByCopyPressure() {
        var h = new Harness(0);
        h.planMs = 20;
        for (int i = 0; i < 4 && h.presentationFps == 30; i++) h.window(true, 175, 125, 2, h.now.get());
        assertEquals(20, h.presentationFps);
        for (int i = 0; i < 7; i++) h.window(true, 175, 125, 2, 0);
        assertTrue(h.effects.contains(Effect.UNCHANGED));
        assertEquals(30, h.presentationFps);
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
        h.rates.afterTraffic(0, SessionFrameRates.Observation.from(window, pipeline, assessment), pipeline, h.now.get(), false, false,
                new SessionFrameRates.Limits(h.presentationFps, h.requestFps, 0), h::adjust);
        assertFalse(h.rates.verifying());
        assertEquals(1, h.adjustments.size());
    }

    @Test public void recoveryCancelsTheInFlightRateMeasurementWithNoVisibleOutput() {
        var h = new Harness(30);
        for (int i = 0; i < 4; i++) h.window(true, 125, 0, 3, 0);
        assertEquals(Result.VERIFYING, h.rates.decision().result());
        h.rates.afterTraffic(0, null, h.pipeline.snapshot(), h.now.get(),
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
        assertFalse(h.rates.applyBudget(1, observation(window, pipeline), pipeline, h.now.get(), action, null, h::adjust));
        assertFalse(h.rates.applyBudget(1, observation(window, pipeline), pipeline, h.now.get(), action, apple, h::adjust));

        h.pipeline.recordOutputState(FramePipelineProgress.OutputType.HDMI, 2, true, false, h.now.get());
        assertFalse(h.rates.applyBudget(1, observation(window, h.pipeline.snapshot()), h.pipeline.snapshot(), h.now.get(), action, standard, h::adjust));
        assertTrue(h.adjustments.isEmpty());
        for (int i = 0; i < 2; i++) {
            h.window(false, 2, 0, 3, 0);
            window = h.metrics.controlWindowAfter(window.number());
            assertFalse(h.rates.applyBudget(1, observation(window, h.pipeline.snapshot()), h.pipeline.snapshot(), h.now.get(), action, standard, h::adjust));
        }
        h.window(false, 2, 0, 3, 0);
        window = h.metrics.controlWindowAfter(window.number());
        assertTrue(h.rates.applyBudget(1, observation(window, h.pipeline.snapshot()), h.pipeline.snapshot(), h.now.get(), action, standard, h::adjust));
        assertFalse(h.rates.applyBudget(1, observation(window, h.pipeline.snapshot()), h.pipeline.snapshot(), h.now.get(), action, standard, h::adjust));
        assertEquals(20, h.requestFps);
        assertEquals(1, h.rates.decision().budgetToken());
        assertEquals(TrafficControlStatus.State.VERIFYING_RATE, TrafficActionCoordinator.displayedStatus(
                TrafficControlStatus.initial(), null, h.rates).state());
        var oldBudget = TrafficControlPreferences.defaults().withSoftBudgetMbPerMin(20);
        h.rates.preferenceChanged(null, oldBudget);
        h.rates.preferenceChanged(oldBudget, oldBudget);
        assertTrue(h.rates.verifying());
        h.rates.preferenceChanged(oldBudget, oldBudget.withSoftBudgetMbPerMin(0));
        assertEquals(Result.CANCELLED, h.rates.decision().result());
    }

    @Test public void severeUiBacklogPreemptsRequestVerificationWithAnAdaptiveOutput() {
        var h = new Harness(30);
        for (int i = 0; i < 4; i++) h.liveWindow(125, 0, 3, 0);
        assertTrue(h.rates.verifying());
        h.rates.preferenceChanged(TrafficControlPreferences.defaults(), TrafficControlPreferences.defaults()
                .withSoftBudgetMbPerMin(20));
        assertTrue(h.rates.verifying());
        h.liveWindow(2, 0, 35, h.now.get());
        assertEquals(Result.CANCELLED, h.rates.decision().result());
        h.liveWindow(2, 0, 35, h.now.get());
        assertEquals(20, h.presentationFps);
        assertEquals(List.of(Reason.RECEIVE_DECODE_PRESSURE, Reason.LOCAL_RENDER_PRESSURE), h.adjustments);
    }

    @Test public void localProtectionRestoresTheTentativeBudgetRateBeforeStartingAPresentationChange() {
        var h = new Harness(30);
        var action = new TrafficAction(1, TrafficAction.Kind.ADJUST_FPS, TrafficAction.Result.PENDING, "soft_budget",
                30, 20, null, null, h.now.get());
        for (int i = 0; i < 3; i++) {
            h.collect(2, 0, 3, 0);
            boolean admitted = h.rates.applyBudget(0, observation(h.metrics.controlWindowAfter(0), h.pipeline.snapshot()), h.pipeline.snapshot(), h.now.get(),
                    action, new SessionFrameRates.Limits(30, 30, 30), h::adjust);
            assertEquals(i == 2, admitted);
        }
        assertEquals(20, h.requestFps);
        h.liveWindow(180, 190, 3, 0);
        assertEquals(20, h.requestFps);
        assertEquals(Result.VERIFYING, h.rates.decision().result());

        h.liveWindow(2, 0, 35, h.now.get());
        assertEquals(30, h.requestFps);
        assertEquals(30, h.presentationFps);
        assertEquals(Result.CANCELLED, h.rates.decision().result());
        assertEquals(30, h.rates.decision().effectiveFps());
        assertEquals(1, h.rates.decision().budgetToken());
        h.liveWindow(2, 0, 35, h.now.get());
        assertEquals(20, h.presentationFps);
    }

    @Test public void fixedPresentationAndRejectedRateCommandsCannotCreateAVerifier() {
        var h = new Harness(30, QualitySettings.DEFAULT.withPresentationRate(30, 0));
        h.acceptRate = false;
        for (int i = 0; i < 4; i++) h.liveWindow(125, 0, 3, 0);
        assertFalse(h.rates.verifying());
        assertTrue(h.adjustments.isEmpty());
        h.acceptRate = true;
        for (int i = 0; i < 3; i++) h.liveWindow(125, 0, 3, 0);
        assertTrue(h.rates.verifying());
        h.liveWindow(2, 0, 35, h.now.get());
        assertEquals(Result.VERIFYING, h.rates.decision().result());
        assertEquals(30, h.presentationFps);

        var local = new Harness(0);
        local.acceptRate = false;
        for (int i = 0; i < 4; i++) local.liveWindow(2, 0, 38, 0);
        assertFalse(local.rates.verifying());
        assertTrue(local.adjustments.isEmpty());
        assertEquals(20, new SessionFrameRates.Limits(30, 30, 0, 20).presentationBudget());
    }

    @Test public void actualRollbackIsReportedWithItsRestoredRateAndHasAnObservableControlLimit() {
        var h = new Harness(0);
        assertFalse(new SessionFrameRates().controlLimited());
        assertFalse(h.rates.controlLimited());
        for (int i = 0; i < 4; i++) h.liveWindow(2, 0, 38, 0);
        assertEquals(20, h.presentationFps);
        h.freshnessMs = 130;
        for (int i = 0; i < 6; i++) h.liveWindow(2, 0, 4, 0);
        assertEquals(30, h.presentationFps);
        assertEquals(30, h.rates.decision().effectiveFps());
        assertEquals(Result.REGRESSED, h.rates.decision().result());
        assertTrue(h.rates.controlLimited());
        assertEquals(TrafficControlStatus.State.CONTROL_LIMIT_REACHED, TrafficActionCoordinator.displayedStatus(
                TrafficControlStatus.initial(), null, h.rates).state());
        var changes = new ArrayList<String>();
        h.rates.reportRestrictions((axis, previous, limit) -> changes.add(axis + " " + limit.result()));
        assertEquals(List.of("PRESENTATION REGRESSED"), changes);
        h.rates.reportRestrictions((axis, previous, limit) -> fail("An unchanged restriction must not emit another log"));
        h.pipeline.recordOutputState(FramePipelineProgress.OutputType.HDMI, 2, true, false, h.now.get());
        h.liveWindow(2, 0, 3, 0);
        h.rates.reportRestrictions((axis, previous, limit) -> {
            assertNull(limit);
            changes.add(axis + " CLEARED");
        });
        assertFalse(h.rates.controlLimited());
        assertEquals(List.of("PRESENTATION REGRESSED", "PRESENTATION CLEARED"), changes);
    }

    @Test public void requestFailureKeepsItsOwnRestrictionWithoutRestrictingThePresentationRate() {
        var h = new Harness(30, QualitySettings.DEFAULT.withPresentationRate(30, 0));
        for (int i = 0; i < 4; i++) h.liveWindow(125, 0, 3, 0);
        assertEquals(20, h.requestFps);
        h.freshnessMs = 130;
        for (int i = 0; i < 6; i++) h.liveWindow(125, 0, 3, 0);
        assertEquals(30, h.requestFps);
        assertEquals(30, h.presentationFps);
        var restrictions = new ArrayList<String>();
        h.rates.reportRestrictions((axis, previous, limit) -> restrictions.add(axis + " " + limit.result()));
        assertEquals(List.of("REQUEST REGRESSED"), restrictions);
    }

    private static SessionFrameRates.Observation observation(SessionMetrics.ControlWindow window,
                                                              FramePipelineProgress.Snapshot progress) {
        var pressure = AdaptivePressurePolicy.assess(window.rates(), window.stages(), progress, TrafficPressure.initial());
        return SessionFrameRates.Observation.from(window, progress, pressure);
    }

    @Test public void rejectedBudgetAttemptLeavesTheSharedDecoderEvidenceAvailable() {
        var h = new Harness(30);
        for (int i = 0; i < 4; i++) {
            h.collect(90, 15, 3, 0);
            var pipeline = h.pipeline.snapshot();
            var window = observation(h.metrics.controlWindowAfter(0), pipeline);
            var ineffectiveBudget = new TrafficAction(1, TrafficAction.Kind.ADJUST_FPS, TrafficAction.Result.PENDING,
                    "soft_budget", 30, 30, null, null, h.now.get());
            var limits = new SessionFrameRates.Limits(h.presentationFps, h.requestFps, 30);
            assertFalse(h.rates.applyBudget(0, window, pipeline, h.now.get(), ineffectiveBudget, limits, h::adjust));
            h.rates.afterTraffic(0, window, pipeline, h.now.get(), false, true, limits, h::adjust);
        }
        assertEquals(20, h.requestFps);
        assertEquals(io.github.externalvnc.common.FramePerformance.Bottleneck.DECODER_PRESSURE,
                h.rates.decision().observation().trigger());
        assertEquals(90, h.rates.decision().observation().beforeCost());
        assertEquals(0, h.rates.decision().budgetToken());
    }

    @Test public void networkChangeRestoresOnlyAnOwnedProvisionalPresentationRate() {
        var h = new Harness(0);
        for (int i = 0; i < 4; i++) h.liveWindow(2, 0, 38, 0);
        assertTrue(h.rates.verifying());
        assertEquals(20, h.presentationFps);
        assertEquals(0, h.rates.cancelNetworkProbe(h.presentationFps, h.requestFps, h::adjust));
        assertEquals(30, h.presentationFps);
        assertEquals(Reason.PROBE_REVERTED, h.adjustments.get(h.adjustments.size() - 1));
        assertEquals(Result.CANCELLED, h.rates.decision().result());
        assertEquals(30, h.rates.decision().effectiveFps());
        assertFalse(h.rates.verifying());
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
        long drawn;
        long freshnessMs = 5;
        long planMs;
        boolean acceptRate = true;

        Harness(int requestFps) {
            this(requestFps, QualitySettings.DEFAULT);
        }

        Harness(int requestFps, QualitySettings settings) {
            this.requestFps = requestFps;
            pipeline.recordOutputState(FramePipelineProgress.OutputType.PAD, 1, true, false, now.get());
            rates.reset(settings, 0);
        }

        void window(boolean enabled, long decode, long payload, long apply, long due) {
            collect(decode, payload, apply, due);
            evaluate(enabled);
        }

        void liveWindow(long decode, long payload, long apply, long due) {
            collect(decode, payload, apply, due);
            var window = metrics.controlWindowAfter(0);
            var progress = pipeline.snapshot();
            var pressure = AdaptivePressurePolicy.assess(window.rates(), window.stages(), progress, TrafficPressure.initial());
            rates.afterTraffic(0, SessionFrameRates.Observation.from(window, progress, pressure), progress, now.get(), false, true,
                    new SessionFrameRates.Limits(presentationFps, requestFps, 30), this::adjust);
        }

        private void collect(long decode, long payload, long apply, long due) {
            if (decode >= 0) {
                int updates = requestFps > 0 ? requestFps * 2 : 80;
                for (int i = 0; i < 3; i++) metrics.inputStarted(2 * MS);
                for (int i = 0; i < updates; i++) {
                    metrics.received(2 * MS, 2 * MS, 20);
                    if (requestFps > 0) {
                        metrics.requested(false);
                        metrics.read(200);
                    }
                    metrics.decodedRectangle(0, 100, 200, 200, payload * MS, decode * MS);
                    if (apply >= 0 && i < presentationFps * 2) {
                        metrics.applied(apply * MS);
                        metrics.drawn(1, ++drawn);
                        metrics.timings().recordStage(SessionMetrics.Stage.DRAW, 2 * MS);
                        metrics.timings().recordStage(SessionMetrics.Stage.DECODE_TO_DRAW, freshnessMs * MS);
                        if (planMs > 0) metrics.timings().planPixels(planMs * MS, 4, 8);
                    }
                }
            }
            pipeline.recordPresentationDue(due);
            now.addAndGet(2 * SECOND);
        }

        void evaluate(boolean enabled) {
            rates.evaluate(metrics, pipeline, now.get(), enabled,
                    new SessionFrameRates.Limits(presentationFps, requestFps, 30), this::adjust);
        }

        boolean adjust(boolean local, Adjustment change) {
            effects.add(change.effect());
            if (!acceptRate || change.fps() == (local ? presentationFps : requestFps)) return false;
            if (local) presentationFps = change.fps();
            else requestFps = change.fps();
            adjustments.add(change.reason());
            return true;
        }
    }
}
