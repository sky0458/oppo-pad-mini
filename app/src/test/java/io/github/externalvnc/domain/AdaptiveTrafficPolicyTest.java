package io.github.externalvnc.domain;

import static io.github.externalvnc.common.EncodingCapabilities.ENCODING_ARD_THOUSANDS;
import static io.github.externalvnc.common.EncodingCapabilities.ENCODING_ZLIB;
import static io.github.externalvnc.common.EncodingCapabilities.ENCODING_ZRLE;
import static io.github.externalvnc.common.EncodingCapabilities.VerificationLevel.DEVICE_VERIFIED;
import static io.github.externalvnc.common.TrafficAction.Kind.ADJUST_FPS;
import static io.github.externalvnc.common.TrafficAction.Kind.NONE;
import static io.github.externalvnc.common.TrafficAction.Kind.SWITCH_DISPLAY_SCOPE;
import static io.github.externalvnc.common.TrafficAction.Kind.SWITCH_ENCODING;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.DisplayScopeStatus.ScopeMode;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficControlMode;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TrafficPressure.Type;
import io.github.externalvnc.common.TrafficPressureReason;
import java.util.List;
import java.util.Set;
import org.junit.Test;

public class AdaptiveTrafficPolicyTest {
    @Test public void budgetRequiresSufficientConfirmedBytesAndHonorsFixedFps() {
        var scenario = new Scenario();
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.preferences = new TrafficControlPreferences(false, false, 5, false, false);
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.confirmed = true;
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.traffic = TrafficEstimate.collecting(100, 50, 0, 50, 0);
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.traffic = estimate(4);
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.traffic = estimate(6);
        assertEquals(ADJUST_FPS, scenario.plan().action().kind());
        assertEquals(20, scenario.plan().action().toFps());
        scenario.fixedFps = 30;
        assertTrue(scenario.plan().softBudgetUnreachable());
        scenario.normalAllowed = false;
        assertTrue(scenario.plan().softBudgetUnreachable());
        scenario.fixedFps = 0;
        assertFalse(scenario.plan().softBudgetUnreachable());
        scenario.targetFps = QualityMode.WEAK_NETWORK.minimumFps;
        assertTrue(scenario.plan().softBudgetUnreachable());
    }

    @Test public void unverifiedAppleSchedulingExposesOnlyEligiblePushControls() {
        var scenario = new Scenario();
        scenario.push = ApplePushStatus.defaultPush(320, 180);
        scenario.pressure = pressure(Type.MIXED_PRESSURE, true);
        scenario.targetFps = QualityMode.WEAK_NETWORK.minimumFps;
        assertTrue(scenario.plan().serverLimitsFurtherOptimization());
        scenario.targetFps = 30;
        assertFalse(scenario.plan().serverLimitsFurtherOptimization());

        scenario.preferences = new TrafficControlPreferences(false, false, 5, true, false);
        scenario.normalAllowed = false;
        scenario.confirmed = true;
        scenario.traffic = estimate(6);
        assertFalse(scenario.plan().softBudgetUnreachable());
        scenario.intervalRejected = true;
        assertFalse(scenario.plan().softBudgetUnreachable());
        scenario.pacingRejected = true;
        assertTrue(scenario.plan().softBudgetUnreachable());
        scenario.pacingRejected = false;
        scenario.normalAllowed = true;
        assertEquals(TrafficAction.ApplePushCommand.REQUEST_PACED, scenario.plan().action().applePushCommand());

        scenario.push = new ApplePushStatus(TrafficControlMode.PushMode.REQUEST_PACED, false, 0,
                0, 0, 320, 180, Set.of(TrafficControlMode.ApplePushCapability.REQUEST_PACING_VERIFIED),
                false, false, "", TrafficControlMode.VerificationPhase.EFFECTIVE);
        scenario.normalAllowed = false;
        assertTrue(scenario.plan().softBudgetUnreachable());
        scenario.normalAllowed = true;
        scenario.confirmed = false;
        assertFalse(scenario.plan().serverLimitsFurtherOptimization());
    }

    @Test public void displayOptimizationRejectsUnidentifiedOrAlreadyAppliedLayouts() {
        var scenario = new Scenario();
        scenario.pressure = pressure(Type.NETWORK_PRESSURE, true);
        scenario.preferences = new TrafficControlPreferences(false, true, 5, false, false);
        scenario.traffic = estimate(6);
        scenario.push = ApplePushStatus.defaultPush(320, 180);
        scenario.confirmed = true;
        scenario.displayCandidate = 4L;

        DisplayScopeStatus[] unavailable = {null, display(ScopeMode.SINGLE_DISPLAY, 2, true, false, false),
                display(ScopeMode.ALL_DISPLAYS, 2, false, false, false),
                display(ScopeMode.ALL_DISPLAYS, 1, true, false, false),
                display(ScopeMode.ALL_DISPLAYS, 2, true, false, true)};
        for (var scope : unavailable) {
            scenario.scope = scope;
            scenario.normalAllowed = false;
            assertTrue(scenario.plan().softBudgetUnreachable());
            scenario.normalAllowed = true;
            assertTrue(scenario.plan().softBudgetUnreachable());
        }
        scenario.scope = display(ScopeMode.ALL_DISPLAYS, 2, true, true, false);
        assertTrue(scenario.plan().softBudgetUnreachable());
        scenario.scope = display(ScopeMode.ALL_DISPLAYS, 2, true, false, false);
        scenario.displayCandidate = null;
        assertTrue(scenario.plan().softBudgetUnreachable());
        scenario.displayCandidate = 4L;
        assertEquals(SWITCH_DISPLAY_SCOPE, scenario.plan().action().kind());
        scenario.normalAllowed = false;
        assertFalse(scenario.plan().softBudgetUnreachable());
    }

    @Test public void decoderPressureRequiresHealthyFasterComparableCandidate() {
        var scenario = experimentalEncoding(Type.DECODER_PRESSURE);
        scenario.current = EncodingMode.ARD_THOUSANDS_PREFERRED;
        scenario.stats = stats(90, entry(ENCODING_ARD_THOUSANDS, 1, 15, 180, 90, 0));
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.stats = stats(90, entry(ENCODING_ZLIB, 3, 15, 210, 10, 0));
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.stats = stats(90, entry(ENCODING_ARD_THOUSANDS, 3, 15, 180, -1, 0));
        assertEquals(NONE, scenario.plan().action().kind());

        var current = entry(ENCODING_ARD_THOUSANDS, 3, 15, 180, 90, 0);
        var faster = entry(ENCODING_ZRLE, 3, 15, 220, 20, 0);
        var fallback = entry(ENCODING_ZLIB, 3, 15, 300, 40, 0);
        scenario.stats = stats(90, current, faster, fallback);
        assertEquals(EncodingMode.ZRLE_PREFERRED, scenario.plan().action().targetEncoding());
        scenario.caps = capabilities(true, Set.of(ENCODING_ARD_THOUSANDS, ENCODING_ZLIB));
        assertEquals(EncodingMode.COMPATIBLE, scenario.plan().action().targetEncoding());
        scenario.caps = capabilities(true, Set.of(ENCODING_ARD_THOUSANDS, ENCODING_ZRLE, ENCODING_ZLIB));
        scenario.stats = stats(90, current, entry(ENCODING_ZRLE, 3, 15, 220, 20, 1), fallback);
        assertEquals(EncodingMode.COMPATIBLE, scenario.plan().action().targetEncoding());
        scenario.stats = stats(90, current, entry(ENCODING_ZRLE, 3, 13, 220, 20, 0));
        assertEquals(NONE, scenario.plan().action().kind());

        scenario.encodingAllowed = false;
        scenario.stats = stats(90, current, faster, fallback);
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.encodingAllowed = true;
        scenario.stats = null;
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.stats = stats(-1, current, faster, fallback);
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.stats = stats(90, current, faster, fallback);
        scenario.current = null;
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.current = EncodingMode.ARD_THOUSANDS_PREFERRED;
        scenario.caps = null;
        assertEquals(NONE, scenario.plan().action().kind());
    }

    @Test public void encodingUpgradeRequiresComparableWorkAndTrustedPolicyForTheCurrentServer() {
        var scenario = experimentalEncoding(Type.NETWORK_PRESSURE);
        var prior = entry(ENCODING_ZLIB, 3, 15, 600, 10, 0);
        var good = entry(ENCODING_ZRLE, 3, 15, 450, 12, 0);
        var apple = entry(ENCODING_ARD_THOUSANDS, 3, 15, 350, 12, 0);
        scenario.stats = stats(18, prior, good, apple);
        assertEquals(SWITCH_ENCODING, scenario.plan().action().kind());
        assertEquals(EncodingMode.ARD_THOUSANDS_PREFERRED, scenario.plan().action().targetEncoding());
        scenario.push = ApplePushStatus.standardRfb();
        assertEquals(EncodingMode.ZRLE_PREFERRED, scenario.plan().action().targetEncoding());
        scenario.current = null;
        assertEquals(EncodingMode.ZRLE_PREFERRED, scenario.plan().action().targetEncoding());
        scenario.caps = scenario.caps.withUnconfirmedPolicy(List.of(ENCODING_ZLIB));
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.caps = capabilities(false, Set.of(ENCODING_ZLIB, ENCODING_ZRLE, ENCODING_ARD_THOUSANDS));
        scenario.push = ApplePushStatus.defaultPush(320, 180);
        assertEquals(EncodingMode.ZRLE_PREFERRED, scenario.plan().action().targetEncoding());
        scenario.stats = stats(-1, prior, good);
        assertEquals(NONE, scenario.plan().action().kind());
        scenario.stats = stats(20, prior, entry(ENCODING_ZRLE, 3, 15, 200, 120, 0));
        assertEquals(NONE, scenario.plan().action().kind());
    }

    private static Scenario experimentalEncoding(Type type) {
        var scenario = new Scenario();
        scenario.pressure = pressure(type, type == Type.NETWORK_PRESSURE);
        scenario.preferences = new TrafficControlPreferences(true, false, 0, false, true);
        scenario.push = ApplePushStatus.defaultPush(320, 180);
        scenario.caps = capabilities(true, Set.of(ENCODING_ZLIB, ENCODING_ZRLE, ENCODING_ARD_THOUSANDS));
        return scenario;
    }

    private static EncodingCapabilities capabilities(boolean apple, Set<Integer> supported) {
        return new EncodingCapabilities(EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE, apple, "RGB565",
                supported, List.of(ENCODING_ZLIB), Set.of(), Set.of(), Set.of(), 0, null)
                .withVerificationLevel(ENCODING_ZLIB, DEVICE_VERIFIED)
                .withVerificationLevel(ENCODING_ZRLE, DEVICE_VERIFIED)
                .withVerificationLevel(ENCODING_ARD_THOUSANDS, DEVICE_VERIFIED);
    }

    private static EncodingStatistics.Entry entry(int id, long rects, long pixels, long bytes, long ms, long errors) {
        return new EncodingStatistics.Entry(id, "", rects, pixels, bytes, 1200, 0, 0, ms, ms, errors, 1, 1, 1);
    }

    private static EncodingStatistics stats(long p95, EncodingStatistics.Entry... entries) {
        return new EncodingStatistics(List.of(entries), ENCODING_ZLIB, "Zlib", false,
                2, .5, 5, p95, 2000, 100, 1, 1, 0);
    }

    private static DisplayScopeStatus display(ScopeMode mode, int screens, boolean supports,
                                               boolean pending, boolean ignored) {
        return new DisplayScopeStatus(mode, null, 0, screens, supports, false, false, 250, 250,
                false, pending, ignored);
    }

    private static TrafficEstimate estimate(double rate) {
        return new TrafficEstimate(TrafficEstimate.State.ACTIVE, 6000, 1000, 0, 1, 0, rate, rate * 60, 1000, 0);
    }

    private static TrafficPressure pressure(Type type, boolean network) {
        return new TrafficPressure(type, TrafficPressure.Level.SEVERE, TrafficPressureReason.SLOW_NETWORK_PROGRESS,
                network, type == Type.DECODER_PRESSURE, false, false, 3, 0, true, false, 1);
    }

    private static final class Scenario {
        TrafficControlPreferences preferences;
        TrafficPressure pressure = TrafficPressure.initial();
        TrafficEstimate traffic;
        ApplePushStatus push;
        DisplayScopeStatus scope;
        Long displayCandidate;
        EncodingMode current = EncodingMode.COMPATIBLE;
        EncodingCapabilities caps;
        EncodingStatistics stats;
        boolean confirmed, intervalRejected, pacingRejected;
        boolean normalAllowed = true, encodingAllowed = true;
        int fixedFps, targetFps = 30;

        AdaptiveTrafficPolicy.Plan plan() {
            var quality = new QualitySettings(QualityMode.WEAK_NETWORK, fixedFps, 0,
                    QualitySettings.Color.RGB565, true);
            return new AdaptiveTrafficPolicy().chooseAdditionalAction(new AdaptiveTrafficPolicy.Input(
                    quality, preferences, pressure, traffic, confirmed, push, intervalRejected, pacingRejected,
                    scope, displayCandidate, caps, stats, current, targetFps, normalAllowed, encodingAllowed, 1, 1));
        }
    }
}
