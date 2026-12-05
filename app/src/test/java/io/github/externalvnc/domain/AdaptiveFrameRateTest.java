package io.github.externalvnc.domain;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.domain.AdaptiveFrameRate.Adjustment;
import io.github.externalvnc.domain.AdaptiveFrameRate.Effect;
import io.github.externalvnc.domain.AdaptiveFrameRate.Load;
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

    @Test public void budgetVerificationRequiresFewerRequestsAndComparableResponsePayloads() {
        Window normal = new Window(30, 30, 50, 5, 5, 2, false, new Load(-1, 6000, 30));
        Window paced = new Window(20, 20, 50, 5, 5, 2, false, new Load(-1, 4000, 20));
        var request = requestPolicy(0);
        assertEquals(20, request.limitForBudget(30, 20, normal, TimeUnit.SECONDS.toNanos(8)).fps());
        assertEquals(Effect.IMPROVED, evaluate(request, 20, paced, 16).effect());

        request.limitForBudget(20, 15, paced, TimeUnit.SECONDS.toNanos(30));
        Window quiet = new Window(1, 1, 50, 4, 4, 2, false, new Load(-1, 50, 15));
        assertEquals(Effect.NONE, evaluate(request, 15, quiet, 38).effect());
        assertEquals(Effect.INSUFFICIENT_EVIDENCE, evaluate(request, 15, quiet, 42).effect());
        assertEquals(15, request.limitForBudget(15, 10, quiet, TimeUnit.SECONDS.toNanos(48)).fps());
        assertEquals(30, requestPolicy(30).limitForBudget(30, 20, normal, TimeUnit.SECONDS.toNanos(8)).fps());
    }

    @Test public void budgetDoesNotSupersedeAVerificationOrRaiseTheRate() {
        Window busy = new Window(30, 30, 50, 5, 5, 2, false, new Load(-1, 6000, 30));
        var request = requestPolicy(0);
        long now = TimeUnit.SECONDS.toNanos(8);
        assertEquals(30, request.limitForBudget(30, 30, busy, now).fps());
        assertEquals(20, request.limitForBudget(30, 20, busy, now).fps());
        assertEquals(20, request.limitForBudget(20, 10, busy, now).fps());
        assertTrue(request.verifying());
    }

    @Test public void requestVerificationRejectsChangesInPayloadAndMissingWireEvidence() {
        Window before = new Window(30, 30, 50, 5, 5, 2, false, new Load(-1, 6000, 30));
        for (long bytes : new long[]{-1, 1000, 8000}) {
            var request = requestPolicy(0);
            request.limitForBudget(30, 20, before, TimeUnit.SECONDS.toNanos(8));
            Window response = new Window(20, 20, 50, 5, 5, 2, false, new Load(-1, bytes, 20));
            assertEquals(Effect.INSUFFICIENT_EVIDENCE, evaluate(request, 20, response, 20).effect());
        }
        var request = requestPolicy(0);
        Window missingStartBytes = new Window(30, 30, 50, 5, 5, 2, false, new Load(-1, -1, 30));
        request.limitForBudget(30, 20, missingStartBytes, TimeUnit.SECONDS.toNanos(8));
        Window response = new Window(20, 20, 50, 5, 5, 2, false, new Load(-1, 4000, 20));
        assertEquals(Effect.INSUFFICIENT_EVIDENCE, evaluate(request, 20, response, 20).effect());
    }

    @Test public void reductionsCanBeVerifiedByActualCopyOrApplicationWorkAtFixedSourceLoad() {
        Window heavy = new Window(60, 30, 50, 35, 40, 20, true, new Load(6000, -1, -1, 1000));
        for (Load lower : new Load[]{new Load(4000, -1, -1, 1000), new Load(6000, -1, -1, 660)}) {
            var policy = policy(0);
            evaluate(policy, 30, heavy, 4);
            evaluate(policy, 30, heavy, 6);
            assertEquals(20, evaluate(policy, 30, heavy, 8).fps());
            Window light = new Window(60, 20, 50, 35, 40, 20, true, lower);
            assertEquals(Effect.IMPROVED, evaluate(policy, 20, light, 16).effect());
        }
    }

    @Test public void probesRespectIntermediateOutputCapsAndAnExplicitPause() {
        var rate = policy(0);
        evaluate(rate, 30, STABLE, 2);
        assertEquals(30, rate.evaluate(30, 59, STABLE, TimeUnit.SECONDS.toNanos(32)).fps());
        assertEquals(30, rate.evaluate(30, 60, STABLE, TimeUnit.SECONDS.toNanos(34), false).fps());
        assertEquals(30, rate.evaluate(30, 60, STABLE, TimeUnit.SECONDS.toNanos(36)).fps());
        assertEquals(60, rate.evaluate(30, 60, STABLE, TimeUnit.SECONDS.toNanos(66)).fps());
    }

    @Test public void aQuieterSourceCannotProveLocalReliefAndInputRegressionIsReported() {
        var local = startReduction();
        Window quieter = new Window(20, 20, 50, 6, 4, 5, false, new Load(100, -1, -1));
        assertEquals(Effect.INSUFFICIENT_EVIDENCE, evaluate(local, 20, quieter, 20).effect());
        var regressed = startReduction();
        Window slowerInput = new Window(60, 20, 50, 6, 4, 60, false);
        assertEquals(Effect.REGRESSED, evaluate(regressed, 20, slowerInput, 16).effect());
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
        assertFalse(new Window(60, 20, 50, 35, 40, 10, false).lowerCost(waiting));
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

    private static AdaptiveFrameRate requestPolicy(int fps) {
        var quality = new QualitySettings(QualityMode.AUTO, fps, 0, QualitySettings.Color.RGB565, false);
        return new AdaptiveFrameRate(quality, Reason.RECEIVE_DECODE_PRESSURE);
    }

    private static Adjustment evaluate(AdaptiveFrameRate policy, int fps, Window window, long seconds) {
        return policy.evaluate(fps, 0, window, TimeUnit.SECONDS.toNanos(seconds));
    }
}
