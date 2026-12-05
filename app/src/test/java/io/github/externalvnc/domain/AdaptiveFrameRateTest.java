package io.github.externalvnc.domain;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.domain.AdaptiveFrameRate.Adjustment;
import io.github.externalvnc.domain.AdaptiveFrameRate.Effect;
import io.github.externalvnc.domain.AdaptiveFrameRate.Window;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class AdaptiveFrameRateTest {
    private static final Window STRESSED = new Window(60, 30, 50, 35, 40, 20, true);
    private static final Window STABLE = new Window(60, 20, 50, 8, 4, 5, false);
    private static final Window UNKNOWN = new Window(-1, 0, 0, -1, -1, -1, false);

    @Test public void fixedSettingAndMinimumHoldDuringPressure() {
        var fixed = policy(30);
        assertEquals(30, evaluate(fixed, 30, STRESSED, 20).fps());
        assertEquals(30, evaluate(fixed, 30, STRESSED, 22).fps());
        assertEquals(30, evaluate(fixed, 30, STRESSED, 24).fps());
        var minimum = policy(0);
        for (int second = 5; second < 15; second++)
            assertEquals(5, evaluate(minimum, 5, STRESSED, second).fps());
        assertFalse(minimum.verifying());
    }

    @Test public void actualLatencyImprovementIsVerifiedAfterCoolingDown() {
        var policy = startReduction();
        assertEquals(Effect.NONE, evaluate(policy, 20, STABLE, 14).effect());
        assertTrue(policy.verifying());
        assertEquals(Effect.IMPROVED, evaluate(policy, 20, STABLE, 16).effect());
        assertFalse(policy.verifying());
    }

    @Test public void reducingFrameCountAloneDoesNotProveRelief() {
        var policy = startReduction();
        Window sameCost = new Window(60, 20, 50, 35, 40, 20, true);
        assertEquals(Effect.UNCHANGED, evaluate(policy, 20, sameCost, 16).effect());
        assertEquals(Reason.NONE, evaluate(policy, 20, STRESSED, 75).reason());
        assertEquals(20, evaluate(policy, 20, STRESSED, 76).fps());
    }

    @Test public void dissimilarWorkCannotVerifyAnAdjustment() {
        var policy = startReduction();
        Window changedWork = new Window(60, 20, 500, 8, 4, 5, false);
        assertEquals(Effect.NONE, evaluate(policy, 20, changedWork, 16).effect());
        assertEquals(Effect.INSUFFICIENT_EVIDENCE, evaluate(policy, 20, changedWork, 20).effect());
        assertFalse(policy.verifying());
    }

    @Test public void severePressureCanReduceOneStepDuringRetryLimitAndNeverOverridesFixedFps() {
        Window severe = new Window(60, 20, 50, 160, 190, 90, true);
        var policy = startReduction();
        assertEquals(Effect.UNCHANGED, evaluate(policy, 20, STRESSED, 16).effect());
        assertEquals(15, evaluate(policy, 20, severe, 18).fps());
        assertEquals(15, evaluate(policy, 15, severe, 20).fps());
        assertEquals(30, evaluate(policy(30), 30, severe, 24).fps());
    }

    @Test public void stableProbeMustIncreaseMeasuredWorkWithoutInputRegression() {
        var accepted = startProbe();
        assertEquals(Effect.PROBE_ACCEPTED, evaluate(accepted, 30,
                new Window(60, 29, 50, 10, 4, 5, false), 40).effect());
        var insufficient = startProbe();
        assertEquals(Effect.NONE, evaluate(insufficient, 30, UNKNOWN, 40).effect());
        assertEquals(new Adjustment(20, Reason.PROBE_REVERTED, Effect.INSUFFICIENT_EVIDENCE),
                evaluate(insufficient, 30, UNKNOWN, 44));
        var slower = startProbe();
        assertEquals(Effect.PROBE_REVERTED, evaluate(slower, 30, STABLE, 40).effect());
        var inputRegression = startProbe();
        assertEquals(Effect.PROBE_REVERTED, evaluate(inputRegression, 30,
                new Window(60, 29, 50, 10, 4, 41, false), 40).effect());
        var pressure = startProbe();
        assertEquals(Effect.PROBE_REVERTED, evaluate(pressure, 30, STRESSED, 40).effect());
    }

    @Test public void externalCapsAndPolicyReplacementsCancelSupersededWork() {
        var capped = policy(0);
        evaluate(capped, 20, STABLE, 2);
        assertEquals(20, capped.evaluate(20, 20, STABLE, TimeUnit.SECONDS.toNanos(32)).fps());
        assertEquals(20, evaluate(capped, 20, UNKNOWN, 33).fps());
        evaluate(capped, 20, new Window(5, 0, 100, 8, 4, 0, false), 70);
        assertFalse(capped.verifying());
        evaluate(capped, 20, STABLE, 80);
        assertEquals(30, evaluate(capped, 20, STABLE, 110).fps());
        assertEquals(15, evaluate(capped, 15, STABLE, 120).fps());
        assertFalse(capped.verifying());
        evaluate(capped, 20, STABLE, 80);
    }

    @Test public void comparesActualQueueCostAndRejectsMissingOrMismatchedWork() {
        var waiting = new Window(60, 30, 50, -1, 40, 10, true);
        assertTrue(new Window(60, 20, 50, -1, 20, 10, true).lowerCost(waiting));
        assertFalse(new Window(60, 20, 50, -1, -1, 10, true).lowerCost(waiting));
        assertTrue(new Window(60, 20, 50, 35, 40, 10, false).lowerCost(waiting));
        assertFalse(new Window(60, 20, 50, 35, 40, 45, false).lowerCost(waiting));
        assertFalse(new Window(60, 20, 50, 35, 40, 10, false).lowerCost(STABLE));
        assertFalse(new Window(60, 20, 10, 35, 40, 10, false).comparable(waiting));
        assertFalse(waiting.comparable(UNKNOWN));
        assertTrue(new Window(60, 20, 50, 35, 40, 10, false)
                .lowerCost(new Window(60, 29, 50, 40, 40, 10, true)));
    }

    @Test public void missingTimingAndEarlyPressureCannotTriggerAPrematureRateChange() {
        var policy = policy(0);
        assertEquals(30, evaluate(policy, 30, STRESSED, 1).fps());
        assertEquals(30, evaluate(policy, 30, STRESSED, 2).fps());
        assertEquals(30, evaluate(policy, 30, STRESSED, 3).fps());
        assertEquals(30, evaluate(policy, 30, new Window(60, 20, 50, -1, 4, 10, false), 4).fps());
        assertEquals(30, evaluate(policy, 30, STRESSED, 9).fps());
    }

    private static AdaptiveFrameRate startReduction() {
        var policy = policy(0);
        assertEquals(30, evaluate(policy, 30, STRESSED, 4).fps());
        assertEquals(30, evaluate(policy, 30, STRESSED, 6).fps());
        assertEquals(new Adjustment(20, Reason.LOCAL_RENDER_PRESSURE, Effect.NONE),
                evaluate(policy, 30, STRESSED, 8));
        return policy;
    }

    private static AdaptiveFrameRate startProbe() {
        var policy = policy(0);
        assertEquals(20, evaluate(policy, 20, STABLE, 2).fps());
        assertEquals(20, evaluate(policy, 20, STABLE, 31).fps());
        assertEquals(new Adjustment(30, Reason.RECOVERY_PROBE, Effect.NONE), evaluate(policy, 20, STABLE, 32));
        return policy;
    }

    private static AdaptiveFrameRate policy(int fps) {
        var quality = new QualitySettings(QualityMode.AUTO, fps, 0, QualitySettings.Color.RGB565, false);
        return new AdaptiveFrameRate(quality, Reason.LOCAL_RENDER_PRESSURE);
    }

    private static Adjustment evaluate(AdaptiveFrameRate policy, int fps, Window window, long seconds) {
        return policy.evaluate(fps, 0, window, TimeUnit.SECONDS.toNanos(seconds));
    }
}
