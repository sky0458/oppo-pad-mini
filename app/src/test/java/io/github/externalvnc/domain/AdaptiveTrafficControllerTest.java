package io.github.externalvnc.domain;

import static io.github.externalvnc.EncodingPolicySamples.observation;
import static io.github.externalvnc.EncodingPolicySamples.samples;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.DisplayScopeStatus.ScopeMode;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficAction.Kind;
import io.github.externalvnc.common.TrafficAction.Result;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.TransportProgress;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/**
 * Unit tests for FR-08, FR-09, FR-12 AdaptiveTrafficController, AdaptiveTrafficPolicy, and
 * TrafficAdjustmentBudget (UT-24 through UT-28, UT-34, NFR-03).
 */
public class AdaptiveTrafficControllerTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    private static QualitySettings weakQuality() {
        return new QualitySettings(QualityMode.WEAK_NETWORK, 0, 0, QualitySettings.Color.RGB565, true);
    }

    private static SessionMetrics.Sample netStressedSample() {
        return new SessionMetrics.Sample(2 * SEC, 400_000L, 1_000L, 4, 4, 4, 4, 0, 0, 60,
                0, 1, 1, 5, 0, 0, 900, 10, 5, 5, 5, 2, 1, 5, 10, 12, 5, 5, 5);
    }

    private static SessionMetrics.Sample decoderStressedSample() {
        return new SessionMetrics.Sample(2 * SEC, 200_000L, 1_000L, 8, 8, 8, 8, 0, 0, 60,
                0, 1, 1, 5, 0, 0, 5, 140, 5, 5, 5, 2, 1, 5, 140, 160, 5, 5, 5);
    }

    private static TrafficEstimate trafficEstimate(double mbPerMin) {
        long windowRx = (long) (mbPerMin * 1_000_000.0 / 6.0);
        return new TrafficEstimate(TrafficEstimate.State.ACTIVE, 10_000L, windowRx, 1_000L,
                mbPerMin * 8.0 / 60.0, 0.01, mbPerMin, mbPerMin * 60.0, 10_000_000L, 10_000L);
    }

    private static EncodingStatistics encDecodeP95(long p95Ms) {
        return new EncodingStatistics(Collections.emptyList(), 1011, "ARD MVS", false, true,
                10.0, 0.9, p95Ms, p95Ms, 1000L, 100L, 0.1f, 0.2f, 0, null);
    }

    @Test public void ut24_defaultPreferencesMatchLegacyFpsOnlyBehaviorWithZeroExtraActions() {
        AdaptiveTrafficController ctrl = new AdaptiveTrafficController(
                weakQuality(), 10, TrafficControlPreferences.defaults());
        DisplayScopeStatus dual = new DisplayScopeStatus(ScopeMode.ALL_DISPLAYS, null, 0, 2, true,
                false, false, 4740L * 2160L, 4740L * 2160L, false, false, false);
        ApplePushStatus appleDefault = ApplePushStatus.defaultPush(4740, 2160);

        for (int i = 0; i < 4; i++) {
            var eval = ctrl.evaluate(netStressedSample(), null,
                    new TransportProgress(20, 20, 20, 1200, -1, -1), null,
                    trafficEstimate(40.0), appleDefault, false, false, dual, 101L,
                    null, EncodingMode.COMPATIBLE, 5, false, (10 + i * 2L) * SEC);
            assertEquals("NFR-03: default-OFF toggles must emit zero extra traffic actions",
                    Kind.NONE, eval.additionalAction().kind());
        }
    }

    @Test public void ut25_pausedByRecoveryNeverEmitsAutoTrafficAdjustments() {
        TrafficControlPreferences allOn = new TrafficControlPreferences(true, true, 5.0, true, true);
        AdaptiveTrafficController ctrl = new AdaptiveTrafficController(weakQuality(), 5, allOn);
        DisplayScopeStatus dual = new DisplayScopeStatus(ScopeMode.ALL_DISPLAYS, null, 0, 2, true,
                false, false, 4740L * 2160L, 4740L * 2160L, false, false, false);

        var eval = ctrl.evaluate(netStressedSample(), null,
                new TransportProgress(20, 20, 20, 1200, -1, -1), null,
                trafficEstimate(40.0), ApplePushStatus.defaultPush(4740, 2160),
                false, false, dual, 101L, null, EncodingMode.COMPATIBLE, 5, true, 10 * SEC);
        assertEquals(TrafficControlStatus.State.PAUSED_BY_RECOVERY, eval.status().state());
        assertEquals(Kind.NONE, eval.additionalAction().kind());
    }

    @Test public void ut26_singleVariablePriorityAndCooldownBetweenAdjustments() {
        TrafficControlPreferences prefs = new TrafficControlPreferences(true, true, 0.0, true, true);
        AdaptiveTrafficController ctrl = new AdaptiveTrafficController(weakQuality(), 5, prefs);
        DisplayScopeStatus dual = new DisplayScopeStatus(ScopeMode.ALL_DISPLAYS, null, 0, 2, true,
                false, false, 4740L * 2160L, 4740L * 2160L, false, false, false);
        ApplePushStatus appleDefault = ApplePushStatus.defaultPush(4740, 2160);

        // First stressed window alone does not fire yet (requires 2 consecutive windows)
        var first = ctrl.evaluate(netStressedSample(), null, new TransportProgress(20, 20, 20, 1200, -1, -1),
                null, trafficEstimate(25.0), appleDefault, false, false, dual, 101L,
                null, EncodingMode.COMPATIBLE, 5, false, 10 * SEC);
        assertEquals(Kind.NONE, first.additionalAction().kind());

        // Second stressed window confirms pressure -> triggers experimental Apple Push first
        var second = ctrl.evaluate(netStressedSample(), null, new TransportProgress(20, 20, 20, 1200, -1, -1),
                null, trafficEstimate(25.0), appleDefault, false, false, dual, 101L,
                null, EncodingMode.COMPATIBLE, 5, false, 12 * SEC);
        assertEquals(Kind.ADJUST_APPLE_PUSH, second.additionalAction().kind());
        ctrl.recordActionOutcome(second.additionalAction().token(), Result.ROLLED_BACK, "ignored", 16 * SEC);

        // Immediately within 15s cooldown -> must NOT fire another action yet!
        var duringCooldown = ctrl.evaluate(netStressedSample(), null,
                new TransportProgress(20, 20, 20, 1200, -1, -1), null,
                trafficEstimate(25.0), appleDefault, true, true, dual, 101L,
                null, EncodingMode.COMPATIBLE, 5, false, 20 * SEC);
        assertEquals(Kind.NONE, duringCooldown.additionalAction().kind());

        // After 15s cooldown (12s + 16s = 28s) with Apple push rejected -> escalates to single display!
        var afterCooldown = ctrl.evaluate(netStressedSample(), null,
                new TransportProgress(20, 20, 20, 1200, -1, -1), null,
                trafficEstimate(25.0), appleDefault, true, true, dual, 101L,
                null, EncodingMode.COMPATIBLE, 5, false, 28 * SEC);
        assertEquals(Kind.SWITCH_DISPLAY_SCOPE, afterCooldown.additionalAction().kind());
        assertEquals(Long.valueOf(101L), afterCooldown.additionalAction().displayId());
    }

    @Test public void ut27_softBudgetReportsUnreachableHonestlyWhenServerLimitsOptimization() {
        // User enables ONLY soft budget (10 MB/min) on Apple default push with single display
        TrafficControlPreferences prefs = new TrafficControlPreferences(false, false, 10.0, false, false);
        AdaptiveTrafficController ctrl = new AdaptiveTrafficController(weakQuality(), 5, prefs);
        DisplayScopeStatus single = new DisplayScopeStatus(ScopeMode.ALL_DISPLAYS, null, 0, 1, false,
                false, false, 1920L * 1080L, 1920L * 1080L, false, false, false);

        // First over-budget window alone does not trigger yet (FR-01 requires 2 consecutive windows)
        var first = ctrl.evaluate(netStressedSample(), null, null, null,
                trafficEstimate(32.0), ApplePushStatus.defaultPush(1920, 1080),
                false, false, single, null, null, EncodingMode.AUTO, 5, false, 10 * SEC);
        assertEquals(Kind.NONE, first.additionalAction().kind());

        // Second consecutive over-budget window confirms unreachable soft budget
        var eval = ctrl.evaluate(netStressedSample(), null, null, null,
                trafficEstimate(32.0), ApplePushStatus.defaultPush(1920, 1080),
                false, false, single, null, null, EncodingMode.AUTO, 5, false, 12 * SEC);
        assertEquals(Kind.SOFT_BUDGET_UNREACHABLE, eval.additionalAction().kind());
        assertTrue(eval.status().softBudgetExceededUnreachable());
        assertTrue(eval.status().serverLimitsFurtherOptimization());
    }

    @Test public void ut28_neverDowngradesEfficientEncodingOnNetworkPressureButLightensOnPureDecoderPressure() {
        TrafficControlPreferences prefs = new TrafficControlPreferences(true, false, 0.0, false, true);
        EncodingCapabilities mvsCaps = new EncodingCapabilities(
                EncodingMode.ARD_MVS_PREFERRED, EncodingMode.ARD_MVS_PREFERRED, true, "RGB565",
                new LinkedHashSet<>(Arrays.asList(0, 1, 6, 16, 1002, 1011)),
                Arrays.asList(1011, 16, 1002, 6, 1, 0),
                new LinkedHashSet<>(Collections.singletonList(1011)),
                Collections.emptySet(), Collections.emptySet(), 0, EncodingCapabilities.FallbackReason.NONE)
                .withVerificationLevel(16, EncodingCapabilities.VerificationLevel.DEVICE_VERIFIED);

        // Ordinary network pressure while already on ARD_MVS_PREFERRED -> MUST NOT downgrade!
        AdaptiveTrafficController netCtrl = new AdaptiveTrafficController(weakQuality(), 5, prefs);
        netCtrl.evaluate(netStressedSample(), encDecodeP95(8L),
                new TransportProgress(20, 20, 20, 1500, -1, -1), null,
                trafficEstimate(20.0), ApplePushStatus.defaultPush(1920, 1080),
                false, false, DisplayScopeStatus.initial(), null, mvsCaps,
                EncodingMode.ARD_MVS_PREFERRED, 5, false, 10 * SEC);
        var netEval = netCtrl.evaluate(netStressedSample(), encDecodeP95(8L),
                new TransportProgress(20, 20, 20, 1500, -1, -1), null,
                trafficEstimate(20.0), ApplePushStatus.defaultPush(1920, 1080),
                false, false, DisplayScopeStatus.initial(), null, mvsCaps,
                EncodingMode.ARD_MVS_PREFERRED, 5, false, 12 * SEC);
        assertEquals("Red line: never downgrade MVS on ordinary network pressure",
                Kind.NONE, netEval.additionalAction().kind());

        // Pure decoder CPU pressure on MVS (no network stress) with authorization -> switch MVS -> ZRLE
        AdaptiveTrafficController decCtrl = new AdaptiveTrafficController(weakQuality(), 5, prefs);
        EncodingStatistics matching = samples(160L, observation(1011, 750L, 160L), observation(16, 1000L, 10L));
        decCtrl.evaluate(decoderStressedSample(), matching,
                new TransportProgress(10, 10, 10, -1, -1, -1), null,
                trafficEstimate(5.0), ApplePushStatus.defaultPush(1920, 1080),
                false, false, DisplayScopeStatus.initial(), null, mvsCaps,
                EncodingMode.ARD_MVS_PREFERRED, 5, false, 10 * SEC);
        var decEval = decCtrl.evaluate(decoderStressedSample(), matching,
                new TransportProgress(10, 10, 10, -1, -1, -1), null,
                trafficEstimate(5.0), ApplePushStatus.defaultPush(1920, 1080),
                false, false, DisplayScopeStatus.initial(), null, mvsCaps,
                EncodingMode.ARD_MVS_PREFERRED, 5, false, 12 * SEC);
        assertEquals(Kind.SWITCH_ENCODING, decEval.additionalAction().kind());
        assertEquals(EncodingMode.ZRLE_PREFERRED, decEval.additionalAction().targetEncoding());
    }

    @Test public void ut34_controlTransientWindowExcludesSelfInducedFullRefreshFromFeedbackDowngrade() {
        TrafficControlPreferences prefs = new TrafficControlPreferences(true, true, 5.0, true, true);
        AdaptiveTrafficController ctrl = new AdaptiveTrafficController(weakQuality(), 10, prefs);
        DisplayScopeStatus dual = new DisplayScopeStatus(ScopeMode.ALL_DISPLAYS, null, 0, 2, true,
                false, false, 4740L * 2160L, 4740L * 2160L, false, false, false);

        // Begin 6s control-transient window (e.g., right after SetDisplay or manual refresh)
        ctrl.beginControlTransient(10 * SEC, 6 * SEC);
        var duringTransient = ctrl.evaluate(netStressedSample(), null,
                new TransportProgress(20, 20, 20, 2500, -1, -1), null,
                trafficEstimate(80.0), ApplePushStatus.defaultPush(4740, 2160),
                false, false, dual, 101L, null, EncodingMode.COMPATIBLE, 10, false, 13 * SEC);
        assertEquals("Control-induced burst must NOT cause FPS or traffic downgrade",
                10, duringTransient.fpsDecision().fps());
        assertEquals(Kind.NONE, duringTransient.additionalAction().kind());
    }
}
