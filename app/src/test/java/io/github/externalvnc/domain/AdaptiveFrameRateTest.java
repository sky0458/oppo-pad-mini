package io.github.externalvnc.domain;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.FramePerformance.Bottleneck;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.domain.AdaptiveFrameRate.Adjustment;
import io.github.externalvnc.domain.AdaptiveFrameRate.Costs;
import io.github.externalvnc.domain.AdaptiveFrameRate.Effect;
import io.github.externalvnc.domain.AdaptiveFrameRate.InputDemand;
import io.github.externalvnc.domain.AdaptiveFrameRate.Load;
import io.github.externalvnc.domain.AdaptiveFrameRate.Window;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class AdaptiveFrameRateTest {
    private static final Window STRESSED = new Window(60, 30, 50, 35, 40, 20, true);
    private static final Window STABLE = new Window(60, 20, 50, 8, 4, 5, false);
    private static final Window UNKNOWN = new Window(-1, 0, 0, -1, -1, -1, false);

    @Test public void nativeUpProbeCanProveCapacityDespiteVariableSourceButNotInputRegression() {
        var accepted = startProbe();
        Window changing = new Window(300, 29, 1000, 12, 4, 5, false,
                Load.UNKNOWN, 4, -1, -1, Costs.LEGACY, true);
        assertEquals(Effect.PROBE_ACCEPTED, verify(accepted, 30, changing, 32).effect());
        var unsafe = startProbe();
        Window delayed = new Window(300, 29, 1000, 12, 4, 50, false,
                Load.UNKNOWN, 4, -1, -1, Costs.LEGACY, true);
        assertEquals(Effect.NONE, verify(unsafe, 30, delayed, 32).effect());
        assertEquals(Effect.INSUFFICIENT_EVIDENCE, evaluate(unsafe, 30, delayed, 52).effect());
    }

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
        assertEquals(Effect.NONE, evaluate(policy, 20, STABLE, 12).effect());
        assertTrue(policy.verifying());
        assertEquals(Effect.IMPROVED, verify(policy, 20, STABLE, 8).effect());
        assertFalse(policy.verifying());
    }

    @Test public void ordinaryPressureCannotDropAnAlreadyNonBindingPresentationLimit() {
        var policy = policy(0);
        var sparse = new Window(30, 10.9f, 50, 40, 40, 3, true);
        for (int second = 12; second < 30; second += 2) assertEquals(20, evaluate(policy, 20, sparse, second).fps());
        assertFalse(policy.verifying());
        for (int second = 30; second < 40; second += 2) {
            assertEquals(30, policy.evaluate(30, 20, STRESSED, TimeUnit.SECONDS.toNanos(second)).fps());
        }
        assertEquals(30, evaluate(policy, 30, STRESSED, 40).fps());
        assertEquals(30, evaluate(policy, 30, STRESSED, 42).fps());
        assertEquals(20, evaluate(policy, 30, STRESSED, 44).fps());
    }

    @Test public void reducingFrameCountAloneDoesNotProveRelief() {
        var policy = startReduction();
        Window sameCost = new Window(60, 20, 50, 35, 40, 20, true);
        assertEquals(new Adjustment(30, Reason.PROBE_REVERTED, Effect.UNCHANGED), verify(policy, 20, sameCost, 8));
        assertTrue(policy.limited());
        for (int now = 20; now <= 100; now += 2) assertEquals(30, evaluate(policy, 30, STRESSED, now).fps());
    }

    @Test public void lockReliefRequiresImprovedWaitOrMissesWithoutAdditionalMisses() {
        var before = measured(costs(50, 6, 200, 1000), 30, 6000);
        assertEquals(50, before.costs().metric(Bottleneck.FRAMEBUFFER_LOCK));
        assertTrue(measured(costs(20, 6, 200, 1000), 30, 6000).relieves(before, true, Bottleneck.FRAMEBUFFER_LOCK));
        assertTrue(measured(costs(50, 2, 200, 1000), 30, 6000).relieves(before, true, Bottleneck.FRAMEBUFFER_LOCK));
        assertFalse(measured(costs(20, 7, 200, 1000), 30, 6000).relieves(before, true, Bottleneck.FRAMEBUFFER_LOCK));
        assertFalse(measured(costs(50, 6, 100, 1000), 30, 6000).relieves(before, true, Bottleneck.FRAMEBUFFER_LOCK));
    }

    @Test public void copyReliefRequiresLowerCopyCostOrAllocationWithStableAmplification() {
        var before = measured(costs(50, 0, 200, 1000), 30, 6000);
        assertTrue(measured(costs(20, 0, 200, 1000), 30, 6000).relieves(before, true, Bottleneck.COPY_PRESSURE));
        assertTrue(measured(costs(50, 0, 100, 1000), 30, 6000).relieves(before, true, Bottleneck.COPY_PRESSURE));
        assertFalse(measured(costs(20, 0, 100, 2000), 30, 6000).relieves(before, true, Bottleneck.COPY_PRESSURE));
        assertFalse(measured(costs(50, 0, 200, 1000), 30, 6000).relieves(before, true, Bottleneck.COPY_PRESSURE));
    }

    @Test public void verifiesTheTriggerEvenIfTheDominantStageChangesAndRecordsMissingInputEvidence() {
        var after = measured(costs(20, 0, 200, 1000), 20, 4000);
        for (var trigger : new Bottleneck[]{Bottleneck.DRAW_PRESSURE, Bottleneck.INPUT_PRESSURE, Bottleneck.DECODER_PRESSURE}) {
            var before = measured(costs(50, 0, 200, 1000), 30, 6000);
            assertTrue(after.relieves(before, trigger == Bottleneck.DRAW_PRESSURE, trigger));
            assertTrue(after.hasSafeguards(before));
        }
        assertFalse(after.hasSafeguards(new Window(30, 30, 50, 20, 20, -1, false)));
        assertFalse(new Window(30, 30, 50, 20, -1, -1, false).hasSafeguards(after));
        var network = measured(costs(50, 0, 200, 1000), 30, 6000);
        var unchanged = costs(50, 0, 200, 1000);
        assertTrue(measured(unchanged, 20, 4000).relieves(network, false, Bottleneck.NETWORK_WAIT));
        assertFalse(measured(unchanged, 20, 6000).relieves(network, false, Bottleneck.NETWORK_WAIT));
        assertFalse(measured(unchanged, 30, 4000).relieves(network, false, Bottleneck.NETWORK_WAIT));
    }

    private static Costs costs(long time, long misses, long bytes, long amplification) {
        return new Costs(InputDemand.NONE, time, misses, time, bytes, amplification, time, time, time, time, time);
    }

    private static Window measured(Costs costs, float requestRate, long receivedBytes) {
        return new Window(requestRate, requestRate, 50, 20, 10, -1, true,
                new Load(-1, receivedBytes, requestRate), 5, 2, -1, costs);
    }

    @Test public void dissimilarWorkCannotVerifyAnAdjustment() {
        var policy = startReduction();
        Window changedWork = new Window(60, 20, 500, 8, 4, 5, false);
        assertEquals(Effect.NONE, evaluate(policy, 20, changedWork, 16).effect());
        assertEquals(Effect.INSUFFICIENT_EVIDENCE, evaluate(policy, 20, changedWork, 28).effect());
        assertFalse(policy.verifying());
    }

    @Test public void severePressureCanReduceOneStepDuringRetryLimitAndNeverOverridesFixedFps() {
        Window severe = new Window(60, 20, 50, 160, 190, 90, true);
        var policy = startReduction();
        assertEquals(15, evaluate(policy, 20, severe, 10).fps());
        assertEquals(15, evaluate(policy, 15, severe, 12).fps());
        assertEquals(15, evaluate(policy, 15, severe, 30).fps());
        assertTrue(policy.limited());
        assertEquals(15, evaluate(policy, 15, severe, 32).fps());
        assertEquals(30, evaluate(policy(30), 30, severe, 24).fps());
    }

    @Test public void stableProbeMustIncreaseMeasuredWorkWithoutInputRegression() {
        var accepted = startProbe();
        assertEquals(Effect.PROBE_ACCEPTED, verify(accepted, 30,
                new Window(60, 29, 50, 10, 4, 5, false), 32).effect());
        var insufficient = startProbe();
        assertEquals(Effect.NONE, evaluate(insufficient, 30, UNKNOWN, 40).effect());
        assertEquals(new Adjustment(20, Reason.PROBE_REVERTED, Effect.INSUFFICIENT_EVIDENCE),
                evaluate(insufficient, 30, UNKNOWN, 52));
        var slower = startProbe();
        assertEquals(Effect.PROBE_REVERTED, verify(slower, 30, STABLE, 32).effect());
        var inputRegression = startProbe();
        assertEquals(Effect.PROBE_REVERTED, verify(inputRegression, 30,
                new Window(60, 29, 50, 10, 4, 41, false), 32).effect());
        var pressure = startProbe();
        assertEquals(Effect.PROBE_REVERTED, verify(pressure, 30, STRESSED, 32).effect());
    }

    @Test public void budgetVerificationRequiresFewerRequestsAndComparableResponsePayloads() {
        Window normal = new Window(30, 30, 50, 5, 5, 2, false, new Load(-1, 6000, 30));
        Window paced = new Window(20, 20, 50, 5, 5, 2, false, new Load(-1, 4000, 20));
        var request = requestPolicy(0);
        assertEquals(20, propose(request, 30, 20, normal, 8).fps());
        assertEquals(Effect.IMPROVED, verify(request, 20, paced, 8).effect());

        assertEquals(15, propose(request, 20, 15, paced, 30).fps());
        Window quiet = new Window(1, 1, 50, 4, 4, 2, false, new Load(-1, 50, 15));
        assertEquals(Effect.NONE, evaluate(request, 15, quiet, 38).effect());
        assertEquals(Effect.INSUFFICIENT_EVIDENCE, evaluate(request, 15, quiet, 50).effect());
        assertEquals(20, request.limitForBudget(20, 10, quiet, TimeUnit.SECONDS.toNanos(54)).fps());
        assertEquals(30, requestPolicy(30).limitForBudget(30, 20, normal, TimeUnit.SECONDS.toNanos(8)).fps());
    }

    @Test public void budgetDoesNotSupersedeAVerificationOrRaiseTheRate() {
        Window busy = new Window(30, 30, 50, 5, 5, 2, false, new Load(-1, 6000, 30));
        var request = requestPolicy(0);
        long now = TimeUnit.SECONDS.toNanos(8);
        assertEquals(30, requestPolicy(0).limitForBudget(30, 30, busy, now).fps());
        assertEquals(20, propose(request, 30, 20, busy, 14).fps());
        assertEquals(20, request.limitForBudget(20, 10, busy, now).fps());
        assertTrue(request.verifying());
    }

    @Test public void requestVerificationRejectsChangesInPayloadAndMissingWireEvidence() {
        Window before = new Window(30, 30, 50, 5, 5, 2, false, new Load(-1, 6000, 30));
        for (long bytes : new long[]{-1, 1000, 8000}) {
            var request = requestPolicy(0);
            propose(request, 30, 20, before, 8);
            Window response = new Window(20, 20, 50, 5, 5, 2, false, new Load(-1, bytes, 20));
            assertEquals(Effect.INSUFFICIENT_EVIDENCE, evaluate(request, 20, response, 28).effect());
        }
        var request = requestPolicy(0);
        Window missingStartBytes = new Window(30, 30, 50, 5, 5, 2, false, new Load(-1, -1, 30));
        propose(request, 30, 20, missingStartBytes, 8);
        Window response = new Window(20, 20, 50, 5, 5, 2, false, new Load(-1, 4000, 20));
        assertEquals(Effect.INSUFFICIENT_EVIDENCE, evaluate(request, 20, response, 28).effect());
    }

    @Test public void reductionsCanBeVerifiedByActualCopyOrApplicationWorkAtFixedSourceLoad() {
        Window heavy = new Window(60, 30, 50, 35, 40, 20, true, new Load(6000, -1, -1, 1000));
        for (Load lower : new Load[]{new Load(4000, -1, -1, 1000), new Load(6000, -1, -1, 660)}) {
            var policy = policy(0);
            evaluate(policy, 30, heavy, 4);
            evaluate(policy, 30, heavy, 6);
            assertEquals(20, evaluate(policy, 30, heavy, 8).fps());
            Window light = new Window(60, 20, 50, 35, 40, 20, true, lower);
            assertEquals(Effect.IMPROVED, verify(policy, 20, light, 8).effect());
        }
    }

    @Test public void probesRespectIntermediateOutputCapsAndAnExplicitPause() {
        var rate = policy(0);
        evaluate(rate, 30, STABLE, 2);
        evaluate(rate, 30, STABLE, 4);
        assertEquals(30, rate.evaluate(30, 59, STABLE, TimeUnit.SECONDS.toNanos(32)).fps());
        assertEquals(30, rate.evaluate(30, 60, STABLE, TimeUnit.SECONDS.toNanos(34), false).fps());
        assertEquals(30, rate.evaluate(30, 60, STABLE, TimeUnit.SECONDS.toNanos(36)).fps());
        assertEquals(60, rate.evaluate(30, 60, STABLE, TimeUnit.SECONDS.toNanos(66)).fps());
    }

    @Test public void aQuieterSourceCannotProveLocalReliefAndInputRegressionIsReported() {
        var local = startReduction();
        Window quieter = new Window(20, 20, 50, 6, 4, 5, false, new Load(100, -1, -1));
        assertEquals(Effect.INSUFFICIENT_EVIDENCE, evaluate(local, 20, quieter, 28).effect());
        var regressed = startReduction();
        Window slowerInput = new Window(60, 20, 50, 6, 4, 60, false);
        assertEquals(Effect.REGRESSED, verify(regressed, 20, slowerInput, 8).effect());
    }

    @Test public void externalCapsAndPolicyReplacementsCancelSupersededWork() {
        var capped = policy(0);
        evaluate(capped, 20, STABLE, 2);
        evaluate(capped, 20, STABLE, 4);
        assertEquals(20, capped.evaluate(20, 20, STABLE, TimeUnit.SECONDS.toNanos(32)).fps());
        assertEquals(20, evaluate(capped, 20, UNKNOWN, 33).fps());
        evaluate(capped, 20, new Window(5, 0, 100, 8, 4, 0, false), 70);
        assertFalse(capped.verifying());
        evaluate(capped, 20, STABLE, 80);
        evaluate(capped, 20, STABLE, 82);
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

    @Test public void unknownInputCannotVerifyOtherwiseLowerCosts() {
        var policy = startReduction();
        Window unknownInput = new Window(60, 20, 50, 5, 5, -1, false);
        assertEquals(Effect.NONE, verify(policy, 20, unknownInput, 8).effect());
        assertEquals(new Adjustment(30, Reason.PROBE_REVERTED, Effect.INSUFFICIENT_EVIDENCE),
                evaluate(policy, 20, unknownInput, 28));
    }

    @Test public void aFresherCopyCannotCompensateForALaterDisplayedFrame() {
        var policy = startReduction();
        Window later = new Window(60, 20, 50, 8, 4, 5, false, Load.UNKNOWN, 115, 0, -1);
        assertEquals(new Adjustment(30, Reason.PROBE_REVERTED, Effect.REGRESSED), verify(policy, 20, later, 8));
    }

    @Test public void aComparableSlowButActiveDesktopCanClearARestrictionWithoutRaisingFps() {
        var policy = startReduction();
        var same = new Window(60, 20, 50, 35, 40, 20, true);
        assertEquals(Effect.UNCHANGED, verify(policy, 20, same, 8).effect());
        assertEquals(io.github.externalvnc.common.AdaptiveRateDecision.Result.UNCHANGED, policy.restriction().result());
        assertEquals(30, policy.restriction().before());
        assertEquals(20, policy.restriction().attempted());
        assertEquals(TimeUnit.SECONDS.toNanos(78), policy.restriction().retryAfterNs());
        for (int second = 20; second < 90; second += 2) evaluate(policy, 30, UNKNOWN, second);
        assertTrue(policy.limited());
        var useful = new Window(18, 17, 50, 7, 5, 2, false);
        for (int second = 90; second < 120; second += 2) {
            assertEquals(30, evaluate(policy, 30, useful, second).fps());
            assertTrue(policy.limited());
        }
        assertEquals(30, evaluate(policy, 30, useful, 120).fps());
        assertFalse(policy.limited());
        assertFalse(policy.verifying());
    }

    @Test public void severeInputRevertsAProbeBeforeTheCooldownHasElapsed() {
        var policy = startProbe();
        Window severe = new Window(60, 28, 50, 10, 10, 100, true);
        assertEquals(new Adjustment(20, Reason.PROBE_REVERTED, Effect.PROBE_REVERTED),
                evaluate(policy, 30, severe, 34));
        assertTrue(policy.limited());
        for (int now = 36; now <= 70; now += 2) assertEquals(20, evaluate(policy, 20, STABLE, now).fps());
    }

    @Test public void lockWaitAndRequestQueueAreMeasuredSeparatelyFromRequestCounts() {
        var before = new Window(30, 30, 50, 20, 30, 5, true, new Load(-1, 6000, 30), 30, 32, -1);
        var reducedLock = new Window(30, 30, 50, 20, 30, 5, true, new Load(-1, 6000, 30), 30, 14, -1);
        assertTrue(reducedLock.lowerCost(before));
        assertFalse(reducedLock.lowerNetworkCost(before));
        var reducedQueue = new Window(30, 30, 50, 20, 10, 5, true, new Load(-1, 6000, 30));
        assertTrue(reducedQueue.lowerNetworkCost(before));
        var noRequests = new Window(30, 30, 50, 20, 30, 5, true, new Load(-1, 6000, 0));
        assertFalse(noRequests.comparableSource(before, false));
        assertFalse(before.comparableSource(noRequests, false));
        var unknownRequests = new Window(30, 30, 50, 20, 30, 5, true);
        assertTrue(unknownRequests.comparableSource(before, false));
        assertTrue(before.comparableSource(unknownRequests, false));
    }

    @Test public void protectiveFloorRespectsWeakModeAndFreshnessCanTriggerProtection() {
        var weak = new QualitySettings(QualityMode.WEAK_NETWORK, 0, 0, QualitySettings.Color.RGB565, false);
        var rate = new AdaptiveFrameRate(weak, Reason.LOCAL_RENDER_PRESSURE);
        var delayed = new Window(60, 8, 50, 20, 30, 5, true, Load.UNKNOWN, 250, 10, -1);
        assertEquals(5, evaluate(rate, 10, delayed, 4).fps());
        assertEquals(10, evaluate(policy(0), 10, delayed, 4).fps());
        assertEquals(10, evaluate(rate, 5, UNKNOWN, 24).fps());
    }

    private static Adjustment verify(AdaptiveFrameRate policy, int fps, Window sample, long changed) {
        assertEquals(Effect.NONE, evaluate(policy, fps, sample, changed + 6).effect());
        assertEquals(Effect.NONE, evaluate(policy, fps, sample, changed + 8).effect());
        return evaluate(policy, fps, sample, changed + 10);
    }

    private static Adjustment propose(AdaptiveFrameRate policy, int fps, int target, Window sample, long changed) {
        for (int offset : new int[]{4, 2}) {
            assertEquals(fps, policy.limitForBudget(fps, target, sample, TimeUnit.SECONDS.toNanos(changed - offset)).fps());
        }
        return policy.limitForBudget(fps, target, sample, TimeUnit.SECONDS.toNanos(changed));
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
        assertEquals(20, evaluate(policy, 20, STABLE, 4).fps());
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
