package io.github.externalvnc.domain;

import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.AdaptiveRateDecision.Observation;
import io.github.externalvnc.common.AdaptiveRateDecision.Restriction;
import io.github.externalvnc.common.AdaptiveRateDecision.Result;
import io.github.externalvnc.common.FramePerformance.Bottleneck;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** One local or request-rate controller on the serialized session dispatcher. */
public final class AdaptiveFrameRate {
    private static final long COOL_DOWN_NS = TimeUnit.SECONDS.toNanos(8);
    private static final long STABLE_NS = TimeUnit.SECONDS.toNanos(30);
    private static final long RETRY_NS = TimeUnit.SECONDS.toNanos(60);
    private static final long SETTLE_NS = TimeUnit.SECONDS.toNanos(4);
    private static final long VERIFY_NS = TimeUnit.SECONDS.toNanos(20);

    public enum Effect { NONE, IMPROVED, UNCHANGED, REGRESSED, INSUFFICIENT_EVIDENCE, PROBE_ACCEPTED, PROBE_REVERTED }
    public record Load(long copiedBytes, long receivedBytes, float requestFps, long applyWorkNs) {
        public static final Load UNKNOWN = new Load(-1, -1, -1);
        public Load(long copiedBytes, long receivedBytes, float requestFps) {
            this(copiedBytes, receivedBytes, requestFps, -1);
        }
    }

    public enum InputDemand { NONE, MEASURED, UNKNOWN }

    public record Costs(InputDemand input, long lockMs, long lockMisses, long copyMs,
                        long allocationBytes, long amplification, long applyMs, long drawMs,
                        long decodeMs, long payloadMs, long inputMs) {
        static final Costs LEGACY = new Costs(InputDemand.UNKNOWN, -1, -1, -1,
                -1, -1, -1, -1, -1, -1, -1);

        long metric(Bottleneck trigger) {
            return switch (trigger) {
                case FRAMEBUFFER_LOCK -> lockMs;
                case COPY_PRESSURE -> copyMs;
                case UI_APPLY_PRESSURE, NATIVE_PRESENTATION_PRESSURE -> applyMs;
                case DRAW_PRESSURE -> drawMs;
                case DECODER_PRESSURE -> decodeMs;
                case NETWORK_WAIT -> payloadMs;
                case INPUT_PRESSURE -> inputMs;
                default -> -1;
            };
        }
    }

    public record Window(float receiveFps, float workFps, long workPerUpdate, long timeP95Ms, long queueP95Ms,
                         long inputP95Ms, boolean pressured, Load load, long freshnessMs, long lockMs,
                         long startedAtNs, Costs costs, boolean nativeCapacity) {
        public Window(float receiveFps, float workFps, long workPerUpdate, long timeP95Ms, long queueP95Ms,
                      long inputP95Ms, boolean pressured, Load load, long freshnessMs, long lockMs,
                      long startedAtNs, Costs costs) {
            this(receiveFps, workFps, workPerUpdate, timeP95Ms, queueP95Ms, inputP95Ms, pressured,
                    load, freshnessMs, lockMs, startedAtNs, costs, false);
        }
        public Window(float receiveFps, float workFps, long workPerUpdate, long timeP95Ms, long queueP95Ms,
                      long inputP95Ms, boolean pressured, Load load, long freshnessMs, long lockMs, long startedAtNs) {
            this(receiveFps, workFps, workPerUpdate, timeP95Ms, queueP95Ms, inputP95Ms, pressured, load, freshnessMs,
                    lockMs, startedAtNs, Costs.LEGACY);
        }
        public Window(float receiveFps, float workFps, long workPerUpdate, long timeP95Ms,
                      long queueP95Ms, long inputP95Ms, boolean pressured, Load load) {
            this(receiveFps, workFps, workPerUpdate, timeP95Ms, queueP95Ms, inputP95Ms, pressured, load, queueP95Ms, -1, -1);
        }

        public Window(float receiveFps, float workFps, long workPerUpdate, long timeP95Ms,
                      long queueP95Ms, long inputP95Ms, boolean pressured) {
            this(receiveFps, workFps, workPerUpdate, timeP95Ms, queueP95Ms, inputP95Ms, pressured, Load.UNKNOWN);
        }

        public boolean severe() {
            return pressured && (inputP95Ms >= 80 || queueP95Ms >= 180 || timeP95Ms >= 150 || freshnessMs >= 240);
        }

        boolean active() { return receiveFps > 0 && workPerUpdate > 0; }

        boolean supportsRecovery() { return active() && workFps > 0 && timeP95Ms >= 0 && freshnessMs >= 0; }

        boolean comparable(Window previous) {
            return active() && previous.active() && similar(workPerUpdate, previous.workPerUpdate);
        }

        boolean comparableSource(Window previous, boolean local) {
            if (!comparable(previous)) return false;
            if (local || load.requestFps() < 0 || previous.load.requestFps() < 0)
                return similar(receiveFps, previous.receiveFps);
            return requestedAndAnswered() && previous.requestedAndAnswered() && similarPayload(previous);
        }

        boolean hasSafeguards(Window other) {
            return freshnessMs >= 0 && other.freshnessMs >= 0
                    && ((inputP95Ms >= 0 && other.inputP95Ms >= 0)
                    || (costs.input == InputDemand.NONE && other.costs.input == InputDemand.NONE));
        }

        boolean regressed(Window previous) {
            return inputP95Ms > Math.max(10, previous.inputP95Ms) + 10
                    || freshnessMs > Math.max(25, previous.freshnessMs * 1.25) + 10;
        }

        private boolean requestedAndAnswered() {
            return load.requestFps() > 0 && receiveFps >= .75f * load.requestFps();
        }

        private boolean similarPayload(Window previous) {
            return load.receivedBytes() > 0 && previous.load.receivedBytes() > 0
                    && similar(load.receivedBytes() / (double) receiveFps, previous.load.receivedBytes() / (double) previous.receiveFps);
        }

        private static boolean similar(double now, double before) {
            double ratio = now / before;
            return ratio >= .8 && ratio <= 1.25;
        }

        boolean lowerCost(Window previous) {
            return !regressed(previous) && (less(timeP95Ms, previous.timeP95Ms)
                    || less(queueP95Ms, previous.queueP95Ms) || less(lockMs, previous.lockMs)
                    || less(load.copiedBytes(), previous.load.copiedBytes())
                    || less(load.applyWorkNs(), previous.load.applyWorkNs()));
        }

        boolean lowerNetworkCost(Window previous) {
            return less(timeP95Ms, previous.timeP95Ms) || less(queueP95Ms, previous.queueP95Ms)
                    || (load.requestFps() < previous.load.requestFps() - 1
                    && less(load.receivedBytes(), previous.load.receivedBytes()));
        }

        boolean relieves(Window before, boolean local, Bottleneck objective) {
            Costs base = before.costs;
            if (base == Costs.LEGACY) return local ? lowerCost(before) : lowerNetworkCost(before);
            return switch (objective) {
                case FRAMEBUFFER_LOCK -> costs.lockMisses <= base.lockMisses
                        && (less(costs.lockMs, base.lockMs) || less(costs.lockMisses, base.lockMisses));
                case COPY_PRESSURE -> costs.amplification <= Math.max(0, base.amplification) * 1.15
                        && (less(costs.copyMs, base.copyMs) || less(costs.allocationBytes, base.allocationBytes));
                case NETWORK_WAIT -> less(costs.payloadMs, base.payloadMs)
                        || (load.requestFps() < before.load.requestFps() - 1
                        && less(load.receivedBytes(), before.load.receivedBytes()));
                default -> less(costs.metric(objective), base.metric(objective));
            };
        }

        private static boolean less(long after, long before) {
            return after >= 0 && before > 0 && after < before * .9;
        }
    }

    public record Adjustment(int fps, Reason reason, Effect effect) { }

    private final QualitySettings settings;
    private final Reason pressureReason;
    private final boolean local;
    private final RateWindows baseline = new RateWindows(), followup = new RateWindows();
    private int pressureWindows, from, expectedFps;
    private final NativeCapacityProbe nativeProbe = new NativeCapacityProbe();
    private long stableSince, changedAt, previouslyChangedAt;
    private Window before;
    private Observation observation = Observation.UNKNOWN;
    private Restriction restriction;
    private boolean protectedInEpisode, previouslyProtected, protective, budgetVerification;

    public AdaptiveFrameRate(QualitySettings settings, Reason pressureReason) {
        this.settings = settings;
        this.pressureReason = pressureReason;
        local = pressureReason == Reason.LOCAL_RENDER_PRESSURE;
    }

    public Adjustment evaluate(int fps, int externalCap, Window sample, long now) {
        return evaluate(fps, externalCap, sample, now, true);
    }

    public Adjustment evaluate(int fps, int externalCap, Window sample, long now, boolean allowProbe) {
        return evaluate(fps, externalCap, sample, now, allowProbe, Bottleneck.UNKNOWN);
    }

    public Adjustment evaluate(int fps, int externalCap, Window sample, long now, boolean allowProbe, Bottleneck driver) {
        if (settings.fixedFps() != 0) return hold(fps, Effect.NONE);
        if (before != null && fps != expectedFps) cancelObservation();
        if (sample.severe() && canProtect(fps)) return protect(fps, sample, now, driver);
        if (before != null) return verify(fps, sample, now);
        observe(sample);
        if (sample.pressured()) return reduce(fps, externalCap, sample, now, driver);
        return considerProbe(fps, externalCap, sample, now, allowProbe);
    }

    public boolean verifying() { return before != null; }
    public boolean limited() { return restriction != null; }
    public Restriction restriction() { return restriction; }
    public void scopeChanged() {
        cancelObservation();
        restriction = null;
        protectedInEpisode = false;
        changedAt = 0;
    }

    private void observe(Window sample) {
        if (!baseline.observe(sample)) stableSince = pressureWindows = 0;
    }
    public Observation observation() { return observation; }

    public void cancelObservation() {
        before = null;
        budgetVerification = false;
        stableSince = 0;
        pressureWindows = 0;
        baseline.clear();
        followup.clear();
        nativeProbe.clear();
    }

    public void rejectAdjustment() {
        cancelObservation();
        changedAt = previouslyChangedAt;
        protectedInEpisode = previouslyProtected;
    }

    public boolean canProtect(int fps) {
        if (settings.fixedFps() != 0 || budgetVerification) return false;
        return (before != null && fps > from) || (!protectedInEpisode && fps > protectiveFloor());
    }

    private int protectiveFloor() {
        return settings.mode() == QualityMode.WEAK_NETWORK ? settings.mode().minimumFps
                : Math.max(10, settings.mode().minimumFps);
    }

    private Adjustment protect(int fps, Window sample, long now, Bottleneck driver) {
        if (before != null && fps > from) return revert(now, Effect.PROBE_REVERTED);
        return change(fps, Math.max(protectiveFloor(), Bounds.step(fps, -1)), sample, now, pressureReason, driver, true);
    }

    private Adjustment reduce(int fps, int externalCap, Window sample, long now, Bottleneck driver) {
        stableSince = 0;
        int candidate = Bounds.step(fps, -1);
        pressureWindows = canRelieveLoad(candidate, externalCap, sample) ? pressureWindows + 1 : 0;
        if (limited() || pressureWindows < 3 || !baseline.full()
                || fps <= settings.mode().minimumFps || now - changedAt < COOL_DOWN_NS) return hold(fps, Effect.NONE);
        return change(fps, candidate, baseline.median(), now, pressureReason, driver, false);
    }

    private boolean canRelieveLoad(int candidate, int externalCap, Window sample) {
        if (!sample.active()) return false;
        return !local || ((externalCap <= 0 || candidate < externalCap) && sample.workFps() >= candidate - 1);
    }

    public Adjustment limitForBudget(int fps, int target, Window sample, long now) {
        if (settings.fixedFps() != 0 || verifying()) return hold(fps, Effect.NONE);
        observe(sample);
        if (limited() || !baseline.full() || target >= fps) return hold(fps, Effect.NONE);
        var adjustment = change(fps, Math.max(Bounds.step(fps, -1), target), baseline.median(), now, pressureReason,
                Bottleneck.NETWORK_WAIT, false);
        budgetVerification = true;
        return adjustment;
    }

    private Adjustment considerProbe(int fps, int externalCap, Window sample, long now, boolean allowProbe) {
        pressureWindows = 0;
        if (!allowProbe || !sample.supportsRecovery()) {
            stableSince = 0;
            return hold(fps, Effect.NONE);
        }
        if (stableSince == 0) stableSince = now;
        if (!readyToReassess(now)) return hold(fps, Effect.NONE);
        restriction = null;
        protective = protectedInEpisode = false;
        if (sample.receiveFps() < fps - 1) return hold(fps, Effect.NONE);
        int next = Bounds.probe(fps, externalCap, settings.cap());
        return next > fps ? change(fps, next, baseline.median(), now, Reason.RECOVERY_PROBE, Bottleneck.UNKNOWN, false)
                : hold(fps, Effect.NONE);
    }

    private boolean readyToReassess(long now) {
        return now - stableSince >= STABLE_NS && baseline.full()
                && (restriction == null || now >= restriction.retryAfterNs());
    }

    private Adjustment verify(int fps, Window sample, long now) {
        long start = sample.startedAtNs() >= 0 ? sample.startedAtNs() : now - TimeUnit.SECONDS.toNanos(2);
        if (start - changedAt >= SETTLE_NS) {
            if (local && fps > from && nativeProbe.observe(before, sample, fps, start))
                return finish(fps, Effect.PROBE_ACCEPTED);
            if (before.hasSafeguards(sample) && sample.comparableSource(before, local))
                followup.observe(sample);
        }
        if (followup.full()) return compare(fps, followup.median(), now);
        if (now - changedAt < VERIFY_NS) return hold(fps, Effect.NONE);
        return decideFailure(fps, sample, now, Effect.INSUFFICIENT_EVIDENCE);
    }

    private Adjustment compare(int fps, Window sample, long now) {
        observation = observeEffect(before, sample, observation.trigger());
        if (fps > from) {
            if (sample.pressured() || sample.regressed(before) || sample.workFps() <= before.workFps() + 1)
                return revert(now, Effect.PROBE_REVERTED);
            return finish(fps, Effect.PROBE_ACCEPTED);
        }
        if (sample.regressed(before)) return decideFailure(fps, sample, now, Effect.REGRESSED);
        boolean improved = sample.relieves(before, local, observation.trigger());
        return improved ? finish(fps, Effect.IMPROVED) : decideFailure(fps, sample, now, Effect.UNCHANGED);
    }

    private Adjustment decideFailure(int fps, Window sample, long now, Effect effect) {
        if (!protective || !sample.severe() || effect == Effect.REGRESSED) return revert(now, effect);
        restrict(now, effect);
        return finish(fps, effect);
    }

    private Adjustment finish(int fps, Effect effect) {
        cancelObservation();
        return hold(fps, effect);
    }

    private Adjustment revert(long now, Effect effect) {
        restrict(now, effect);
        int stable = from;
        finish(stable, effect);
        return new Adjustment(stable, Reason.PROBE_REVERTED, effect);
    }

    private void restrict(long now, Effect effect) {
        restriction = new Restriction(Result.valueOf(effect.name()), observation.trigger(), from, expectedFps, now,
                now + RETRY_NS, STABLE_NS);
    }

    private Adjustment change(int fps, int next, Window sample, long now, Reason reason, Bottleneck driver, boolean emergency) {
        cancelObservation();
        before = sample;
        observation = observeEffect(sample, null, driver);
        from = fps;
        expectedFps = next;
        previouslyChangedAt = changedAt;
        previouslyProtected = protectedInEpisode;
        changedAt = now;
        protective = emergency;
        protectedInEpisode |= emergency;
        return new Adjustment(next, reason, Effect.NONE);
    }

    private static Observation observeEffect(Window baseline, Window after, Bottleneck trigger) {
        return new Observation(trigger, baseline.costs.metric(trigger), after == null ? -1 : after.costs.metric(trigger));
    }

    private static final class Bounds {
        private static final int[] RATES = FrameRate.values();

        static int probe(int fps, int externalCap, int configuredCap) {
            int cap = externalCap > 0 ? Math.min(externalCap, configuredCap) : configuredCap;
            return Math.min(step(fps, 1), floorRate(cap));
        }

        private static int step(int fps, int direction) {
            int index = Arrays.binarySearch(RATES, fps);
            return RATES[Math.max(0, Math.min(RATES.length - 1, index + direction))];
        }

        private static int floorRate(int cap) {
            int index = Arrays.binarySearch(RATES, cap);
            return index >= 0 ? RATES[index] : RATES[Math.max(0, -index - 2)];
        }
    }

    private static Adjustment hold(int fps, Effect effect) { return new Adjustment(fps, Reason.NONE, effect); }
}
