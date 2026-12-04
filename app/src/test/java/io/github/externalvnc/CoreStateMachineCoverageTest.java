package io.github.externalvnc;

import static io.github.externalvnc.EncodingPolicySamples.observation;
import static io.github.externalvnc.EncodingPolicySamples.samples;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingCapabilities.VerificationLevel;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TrafficPressure.Level;
import io.github.externalvnc.common.TrafficPressure.Type;
import io.github.externalvnc.common.TrafficPressureReason;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.domain.AdaptiveTrafficPolicy;
import io.github.externalvnc.domain.DisplayScopeController;
import io.github.externalvnc.domain.TrafficAdjustmentBudget;
import io.github.externalvnc.domain.TrafficPressureEvaluator;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/**
 * State-transition and edge-branch tests for v0.15.1 core traffic, encoding, identity,
 * and display-scope state machines (FR-12 JaCoCo coverage gate).
 */
public class CoreStateMachineCoverageTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);
    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);

    @Test
    public void operationIdentityAndFrameMetadataBranches() {
        OperationIdentity id = OperationIdentity.of(10L, 2L, 5L, 9L, 3L, 77L, OperationType.ENCODING_SWITCH);
        assertTrue(id.matchesSession(10L, 2L));
        assertFalse(id.matchesSession(11L, 2L));
        assertFalse(id.matchesSession(10L, 3L));
        assertTrue(id.matchesEpochAndGeneration(2L, 5L));
        assertFalse(id.matchesEpochAndGeneration(3L, 5L));
        assertFalse(id.matchesEpochAndGeneration(2L, 6L));
        assertTrue(id.matchesOutput(3L));
        assertTrue(id.matchesOutput(0L));
        assertFalse(id.matchesOutput(4L));
        assertTrue(id.matchesFull(10L, 2L, 5L, 3L));
        assertFalse(id.matchesFull(10L, 2L, 6L, 3L));
        assertFalse(id.matchesFull(10L, 2L, 5L, 4L));
        assertTrue(id.matchesAllowingGenerationAdvance(10L, 2L, 6L, 3L));
        assertFalse(id.matchesAllowingGenerationAdvance(10L, 2L, 4L, 3L));
        assertFalse(id.matchesAllowingGenerationAdvance(10L, 2L, 6L, 4L));

        OperationIdentity defaulted = new OperationIdentity(null, null, null, 0L, null);
        assertEquals(OperationType.TRAFFIC_ACTION, defaulted.operationType());
        assertTrue(defaulted.matchesOutput(99L));

        FrameMetadata legacy = FrameMetadata.legacy(1L, 2L, 3L, true, 123L);
        assertTrue(legacy.framebufferCompleteTrusted());
        assertFalse(legacy.framebufferTainted());
        assertEquals(123L, legacy.decodedAtNs());

        FrameMetadata tainted = FrameMetadata.trusted(1L, 2L, 3L, 100L, 100L, true, true, true, 0L);
        assertFalse(tainted.framebufferCompleteTrusted());
        assertTrue(tainted.framebufferTainted());
    }

    @Test
    public void trafficAdjustmentBudgetBranches() {
        TrafficAdjustmentBudget budget = new TrafficAdjustmentBudget();
        assertEquals(TrafficAdjustmentBudget.DEFAULT_NORMAL_COOLDOWN_NS, budget.normalCooldownNs());
        assertEquals(TrafficAdjustmentBudget.DEFAULT_ENCODING_COOLDOWN_NS, budget.encodingCooldownNs());
        assertEquals(0L, budget.currentToken());
        assertEquals(1L, budget.nextToken());
        assertTrue(budget.canAdjustNormal(10 * SEC));
        assertTrue(budget.canAdjustEncoding(10 * SEC));

        budget.beginControlTransient(10 * SEC);
        assertTrue(budget.isInControlTransient(12 * SEC));
        assertFalse(budget.canAdjustNormal(12 * SEC));
        assertFalse(budget.canAdjustEncoding(12 * SEC));
        assertFalse(budget.isInControlTransient(17 * SEC));

        budget.beginSyncAwareControlTransient(20 * SEC);
        assertTrue(budget.isInControlTransient(30 * SEC));
        assertFalse(budget.isInControlTransient(36 * SEC));
        budget.onTransientFrameSynced(37 * SEC);

        budget.recordEncodingAction(40 * SEC);
        assertFalse(budget.canAdjustNormal(45 * SEC));
        assertFalse(budget.canAdjustEncoding(90 * SEC));
        assertTrue(budget.canAdjustNormal(56 * SEC));
        assertTrue(budget.canAdjustEncoding(101 * SEC));

        budget.reset();
        assertTrue(budget.canAdjustEncoding(45 * SEC));
    }

    @Test
    public void trafficPressureEvaluatorAllDimensionsAndLevels() {
        TrafficPressureEvaluator eval = new TrafficPressureEvaluator();
        assertNotNull(eval.config());
        assertEquals(Type.UNKNOWN, eval.evaluate(null, null, null, null, 30, SEC).type());
        eval.reset();
        assertEquals(Type.UNKNOWN, eval.last().type());

        AtomicLong clk = new AtomicLong(10 * SEC);
        FramePipelineProgress pipe = new FramePipelineProgress(1L, clk::get);
        pipe.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, 10 * SEC);
        pipe.rectangleProgress().start(EncodingId.ZLIB, 1920, 1080, 1_000_000L, 10 * SEC);
        pipe.rectangleProgress().payloadConsumed(100_000L, 10 * SEC + 250 * MS);

        SessionMetrics.Sample activeSample = sample(2 * SEC, 6, 6, 400_000L, 10, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        clk.set(10 * SEC + 250 * MS);
        assertTrue(eval.evaluate(activeSample, null, null, pipe.snapshot(clk.get()), 30, clk.get()).networkStressed());

        clk.set(11 * SEC + 500 * MS);
        pipe.rectangleProgress().payloadConsumed(300_000L, clk.get());
        assertTrue(eval.evaluate(activeSample, null, null, pipe.snapshot(clk.get()), 30, clk.get()).networkStressed());

        clk.set(14 * SEC + 500 * MS);
        pipe.rectangleProgress().payloadConsumed(500_000L, clk.get());
        assertEquals(Level.SEVERE,
                eval.evaluate(activeSample, null, null, pipe.snapshot(clk.get()), 30, clk.get()).level());

        // Write blocked & messageAge branches
        TransportProgress msgLight = new TransportProgress(50, 50, 50, 200, -1, 0);
        assertTrue(eval.evaluate(activeSample, null, msgLight, null, 30, 20 * SEC).networkStressed());
        TransportProgress msgMod = new TransportProgress(50, 50, 50, 900, -1, 300);
        assertEquals(Level.MODERATE, eval.evaluate(activeSample, null, msgMod, null, 30, 22 * SEC).level());
        TransportProgress msgSev = new TransportProgress(50, 50, 50, 3_500, -1, 2_500);
        assertEquals(Level.SEVERE, eval.evaluate(activeSample, null, msgSev, null, 30, 24 * SEC).level());
        TransportProgress msgCrit = new TransportProgress(6_000, 6_000, 6_000, 6_000, -1, 0);
        assertEquals(Level.CRITICAL, eval.evaluate(activeSample, null, msgCrit, null, 30, 26 * SEC).level());

        // Render apply lag & draw lag branches
        SessionMetrics.Sample applyLag = sample(2 * SEC, 6, 6, 50_000L, 10, 40, 0, 1, 50, 0, 0, 0, 0, 0);
        assertTrue(eval.evaluate(applyLag, null, null, null, 30, 28 * SEC).renderStressed());
        SessionMetrics.Sample applyMod = sample(2 * SEC, 6, 6, 50_000L, 10, 80, 0, 1, 50, 0, 0, 0, 0, 0);
        assertEquals(Level.MODERATE, eval.evaluate(applyMod, null, null, null, 30, 30 * SEC).level());

        FramePipelineProgress drawPipe = new FramePipelineProgress(1L, clk::get);
        drawPipe.recordGenerationChanged(1L, 30 * SEC);
        drawPipe.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, 30 * SEC);
        drawPipe.recordFrameApplied(1L, 1L, 30 * SEC);
        clk.set(30 * SEC + 700 * MS);
        assertEquals(Level.MODERATE,
                eval.evaluate(activeSample, null, null, drawPipe.snapshot(clk.get()), 30, clk.get()).level());
        clk.set(32 * SEC + 500 * MS);
        assertEquals(Level.SEVERE,
                eval.evaluate(activeSample, null, null, drawPipe.snapshot(clk.get()), 30, clk.get()).level());

        // Input pressure LIGHT, MODERATE, SEVERE, CRITICAL
        assertEquals(Level.LIGHT, eval.evaluate(
                sample(2 * SEC, 4, 4, 10_000L, 5, 5, 0, 0, 0, 18, 18, 10, 50, 80),
                null, null, null, 30, 35 * SEC).level());
        assertEquals(Level.MODERATE, eval.evaluate(
                sample(2 * SEC, 4, 4, 10_000L, 5, 5, 0, 0, 0, 4, 4, 180, 180, 180),
                null, null, null, 30, 37 * SEC).level());
        assertEquals(Level.SEVERE, eval.evaluate(
                sample(2 * SEC, 4, 4, 10_000L, 5, 5, 0, 0, 0, 4, 65, 350, 350, 350),
                null, null, null, 30, 39 * SEC).level());
        assertEquals(Level.CRITICAL, eval.evaluate(
                sample(2 * SEC, 4, 4, 10_000L, 5, 5, 0, 0, 0, 4, 65, 1_200, 1_200, 1_200),
                null, null, null, 30, 41 * SEC).level());
    }

    @Test
    public void adaptiveTrafficPolicyUpgradesDowngradesAndLevers() {
        QualitySettings autoQ = new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true);
        TrafficControlPreferences expPrefs = new TrafficControlPreferences(true, true, 0.0, true, true);

        // 1. Decoder pressure downgrades MVS -> COMPATIBLE when ZRLE is failed
        EncodingCapabilities mvsZrleFailed = new EncodingCapabilities(
                EncodingMode.ARD_MVS_PREFERRED, EncodingMode.ARD_MVS_PREFERRED, true, "RGB565_LE",
                Set.of(EncodingId.ARD_MVS, EncodingId.ZRLE, EncodingId.ZLIB, EncodingId.RAW),
                List.of(EncodingId.ARD_MVS, EncodingId.ZLIB, EncodingId.RAW),
                Set.of(EncodingId.ARD_MVS), Set.of(EncodingId.ARD_MVS, EncodingId.ZLIB),
                Set.of(EncodingId.ZRLE), 0, null);
        TrafficPressure decSevere = new TrafficPressure(Type.DECODER_PRESSURE, Level.SEVERE,
                TrafficPressureReason.DECODE_LATENCY_HIGH,
                false, true, false, false, 2, 0, true, false, 10 * SEC);
        AdaptiveTrafficPolicy policy = new AdaptiveTrafficPolicy();
        var downPlan = policy.chooseAdditionalAction(new AdaptiveTrafficPolicy.Input(
                autoQ, expPrefs, decSevere, TrafficEstimate.paused(0L, 0L), false,
                ApplePushStatus.defaultPush(1920, 1080), false, false,
                DisplayScopeStatus.initial(), null, mvsZrleFailed,
                samples(160L, observation(EncodingId.ARD_MVS, 750L, 160L),
                        observation(EncodingId.ZLIB, 2000L, 12L)),
                EncodingMode.ARD_MVS_PREFERRED, 10, true, true, 1L, 10 * SEC));
        assertEquals(TrafficAction.Kind.SWITCH_ENCODING, downPlan.action().kind());
        assertEquals(EncodingMode.COMPATIBLE, downPlan.action().targetEncoding());

        // 2. Device-verified Thousands beats Zlib with matching measurements.
        EncodingCapabilities verifiedApple = new EncodingCapabilities(
                EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE, true, "RGB565_LE",
                Set.of(EncodingId.ARD_MVS, EncodingId.ARD_THOUSANDS, EncodingId.ZRLE, EncodingId.ZLIB, EncodingId.RAW),
                List.of(EncodingId.ZLIB, EncodingId.RAW),
                Set.of(EncodingId.ZLIB, EncodingId.ARD_THOUSANDS, EncodingId.ARD_MVS),
                Set.of(EncodingId.ZLIB, EncodingId.ZRLE, EncodingId.ARD_THOUSANDS, EncodingId.ARD_MVS),
                Set.of(), 0, null);
        assertEquals(VerificationLevel.SESSION_OBSERVED, verifiedApple.verificationLevel(EncodingId.ARD_MVS));
        verifiedApple = verifiedApple.withVerificationLevel(EncodingId.ARD_THOUSANDS, VerificationLevel.DEVICE_VERIFIED);
        EncodingStatistics stats = samples(20L, observation(EncodingId.ZLIB, 2000L, 20L),
                observation(EncodingId.ARD_THOUSANDS, 1000L, 12L),
                observation(EncodingId.ARD_MVS, 500L, 12L));
        TrafficPressure netSevere = new TrafficPressure(Type.NETWORK_PRESSURE, Level.SEVERE,
                TrafficPressureReason.SLOW_NETWORK_PROGRESS,
                true, false, false, false, 2, 0, true, false, 20 * SEC);
        var upPlan = policy.chooseAdditionalAction(new AdaptiveTrafficPolicy.Input(
                autoQ, expPrefs, netSevere, TrafficEstimate.paused(0L, 0L), false,
                ApplePushStatus.defaultPush(1920, 1080), true, true,
                DisplayScopeStatus.initial(), null, verifiedApple, stats,
                EncodingMode.COMPATIBLE, 30, true, true, 2L, 20 * SEC));
        assertEquals(TrafficAction.Kind.SWITCH_ENCODING, upPlan.action().kind());
        assertEquals(EncodingMode.ARD_THOUSANDS_PREFERRED, upPlan.action().targetEncoding());

        // 3. Soft budget with dual-display switch lever
        TrafficEstimate overBudget = new TrafficEstimate(TrafficEstimate.State.ACTIVE,
                10_000L, 8_000_000L, 100_000L, 6.4, 0.08, 48.0, 2880.0, 8_000_000L, 100_000L);
        TrafficControlPreferences budgetPrefs = new TrafficControlPreferences(false, true, 10.0, true, false);
        DisplayScopeStatus dualScope = new DisplayScopeStatus(DisplayScopeStatus.ScopeMode.ALL_DISPLAYS,
                null, -1, 2, true, false, false, 4_000_000L, 4_000_000L, false, false, false);
        var leverPlan = policy.chooseAdditionalAction(new AdaptiveTrafficPolicy.Input(
                autoQ, budgetPrefs, TrafficPressure.initial(), overBudget, true,
                ApplePushStatus.defaultPush(3840, 1080), true, true,
                dualScope, 202L, verifiedApple, stats,
                EncodingMode.COMPATIBLE, 10, true, true, 3L, 30 * SEC));
        assertEquals(TrafficAction.Kind.SWITCH_DISPLAY_SCOPE, leverPlan.action().kind());
    }

    @Test
    public void displayScopeControllerEdgeTransitions() {
        DisplayScopeController ds = new DisplayScopeController();
        RemoteDisplay d1 = new RemoteDisplay(10L, 0, 0, 1920, 1080, false);
        RemoteDisplay d2 = new RemoteDisplay(20L, 1920, 0, 1920, 1080, false);
        ds.onRemoteDisplaysChanged(List.of(d1, d2), true);
        assertEquals(10L, ds.pickAutoTargetDisplay().id);
        assertFalse(ds.onServerGeometry(3840, 1080, null));
        ds.onSwitchRequested(20L, true, 10 * SEC);
        assertTrue(ds.onServerGeometry(1920, 1080, 20L));
        assertFalse(ds.onServerGeometry(3840, 1080, 999L));
        assertEquals(DisplayScopeStatus.ScopeMode.ALL_DISPLAYS, ds.status().mode());
        ds.onSwitchRequested(20L, false, 20 * SEC);
        assertTrue(ds.onServerGeometry(1920, 1080, 20L));
        ds.onRemoteDisplaysChanged(List.of(d1, new RemoteDisplay(30L, 1920, 0, 1920, 1080, true)), true);
        assertEquals(DisplayScopeStatus.ScopeMode.ALL_DISPLAYS, ds.status().mode());
        ds.onRemoteDisplaysChanged(List.of(d1), true);
        assertEquals(Long.valueOf(10L), ds.status().activeDisplayId());
        ds.onRemoteDisplaysChanged(null, false);
        assertEquals(0, ds.status().totalDisplays());
    }

    @Test
    public void encodingSwitchCoordinatorFastLoopbackSendFailureRollbackAndCeiling() {
        EncodingSwitchCoordinator coord = new EncodingSwitchCoordinator();
        List<Integer> prior = List.of(EncodingId.ZLIB, EncodingId.RAW);
        List<Integer> target = List.of(EncodingId.ZRLE, EncodingId.ZLIB, EncodingId.RAW);

        // 1. Fast-loopback target observed + published + applied during SENDING -> markFlushed commits directly
        var plan = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                prior, target, false, true, 1L, 10 * SEC);
        assertNotNull(plan);
        assertTrue(coord.isWaitingSafeBoundary());
        assertFalse(coord.wasWireSent());
        assertNotNull(coord.takeReadyForBoundaryFlush(11 * SEC));
        assertTrue(coord.beginSending(plan.switchGeneration(), 12 * SEC));
        assertTrue(coord.onDecodedRectangle(EncodingId.ZRLE, true));
        assertTrue(coord.onTargetFramePublished(1L, 5L, 12 * SEC));
        assertFalse(coord.onFrameApplied(1L, 5L));
        assertTrue(coord.markFlushed(plan.switchGeneration(), 12 * SEC + MS));
        assertEquals(EncodingSwitchCoordinator.State.EFFECTIVE, coord.snapshot().state());
        assertTrue(coord.wasWireSent());

        // 2. Fast-loopback target observed + published during SENDING -> WAITING_FRAME_APPLY
        var plan2 = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                prior, target, false, true, 2L, 20 * SEC);
        assertNotNull(coord.takeReadyForBoundaryFlush(21 * SEC));
        assertTrue(coord.beginSending(plan2.switchGeneration(), 22 * SEC));
        assertTrue(coord.onDecodedRectangle(EncodingId.ZRLE, true));
        assertTrue(coord.onTargetFramePublished(2L, 7L, 22 * SEC));
        assertTrue(coord.markFlushed(plan2.switchGeneration(), 22 * SEC + MS));
        assertEquals(EncodingSwitchCoordinator.State.WAITING_FRAME_APPLY, coord.snapshot().state());
        assertFalse(coord.onFrameApplied(2L, 6L));
        assertTrue(coord.onFrameApplied(2L, 7L));

        // 3. onSendFailed terminates cleanly before wire flush
        var plan3 = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                prior, target, false, true, 3L, 30 * SEC);
        assertNotNull(coord.takeReadyForBoundaryFlush(31 * SEC));
        assertTrue(coord.beginSending(plan3.switchGeneration(), 32 * SEC));
        assertNotNull(coord.onSendFailed(plan3.switchGeneration(), 33 * SEC));
        assertEquals(EncodingSwitchCoordinator.State.SEND_OUTCOME_UNKNOWN, coord.snapshot().state());
        assertNull(coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                prior, target, false, true, 4L, 40 * SEC));
        coord = new EncodingSwitchCoordinator();

        // 4. Rollback verification receiving prior pixel encoding
        var plan4 = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                prior, target, false, true, 4L, 40 * SEC);
        assertNotNull(coord.takeReadyForBoundaryFlush(41 * SEC));
        assertTrue(coord.beginSending(plan4.switchGeneration(), 42 * SEC));
        assertTrue(coord.markFlushed(plan4.switchGeneration(), 43 * SEC));
        assertEquals(EncodingSwitchCoordinator.TimeoutOutcome.ROLLBACK_VERIFY_TIMEOUT,
                coord.checkTimeout(55 * SEC));
        assertNotNull(coord.takeRollbackForBoundaryFlush(56 * SEC));
        assertTrue(coord.beginRollbackSend(plan4.switchGeneration(), 56 * SEC));
        assertTrue(coord.markRollbackFlushed(plan4.switchGeneration(), 56 * SEC));
        assertEquals(EncodingSwitchCoordinator.State.ROLLBACK_VERIFYING, coord.snapshot().state());
        assertFalse(coord.onDecodedRectangle(EncodingId.ZRLE, true));
        assertFalse(coord.onDecodedRectangle(EncodingId.ZLIB, true));
        assertTrue(coord.snapshot().rollbackObserved());
        assertEquals(EncodingSwitchCoordinator.State.ROLLBACK_VERIFYING, coord.snapshot().state());
        assertEquals(EncodingSwitchCoordinator.TimeoutOutcome.ROLLBACK_TIMED_OUT, coord.checkTimeout(66 * SEC));
        assertEquals(EncodingSwitchCoordinator.State.ROLLBACK_UNCONFIRMED, coord.snapshot().state());
        coord = new EncodingSwitchCoordinator();

        // 5. Hard overall ceiling timeout
        var plan5 = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                prior, target, false, true, 5L, 100 * SEC);
        assertNotNull(coord.takeReadyForBoundaryFlush(101 * SEC));
        assertEquals(EncodingSwitchCoordinator.TimeoutOutcome.FAILED_BEFORE_WIRE,
                coord.checkTimeout(170 * SEC));
        assertEquals(EncodingSwitchCoordinator.State.FAILED, coord.snapshot().state());
    }

    private static SessionMetrics.Sample sample(long elapsedNs, int received, int applied, long rxBytes,
                                                long firstByteP90Ms, long applyP90Ms, int collapsed,
                                                int renderPeak, long peakRenderAgeMs,
                                                int inputDepth, int inputPeak, long inputAgeMs,
                                                long inputWaitP90Ms, long inputWaitP95Ms) {
        return new SessionMetrics.Sample(elapsedNs, rxBytes, 1000L,
                received, applied, applied, 0, 0, collapsed, 20, inputDepth, inputPeak,
                renderPeak, peakRenderAgeMs, inputDepth, inputAgeMs,
                firstByteP90Ms, 10, applyP90Ms, inputWaitP90Ms, inputWaitP95Ms, 5,
                renderPeak, peakRenderAgeMs, 10, 10, applyP90Ms, applyP90Ms, inputWaitP90Ms);
    }
}
