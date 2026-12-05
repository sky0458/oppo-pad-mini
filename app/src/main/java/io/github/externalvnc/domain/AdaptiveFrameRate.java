package io.github.externalvnc.domain;

import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Adjusts one control at a time and compares completed windows with similar work per update. */
public final class AdaptiveFrameRate {
    private static final long COOL_DOWN_NS = TimeUnit.SECONDS.toNanos(8);
    private static final long STABLE_NS = TimeUnit.SECONDS.toNanos(30);
    private static final long RETRY_NS = TimeUnit.SECONDS.toNanos(60);
    private static final long VERIFY_NS = TimeUnit.SECONDS.toNanos(12);
    private static final int[] RATES = FrameRate.values();

    public enum Effect { NONE, IMPROVED, UNCHANGED, REGRESSED, INSUFFICIENT_EVIDENCE, PROBE_ACCEPTED, PROBE_REVERTED }
    public record Load(long copiedBytes, long receivedBytes, float requestFps, long applyWorkNs) {
        public static final Load UNKNOWN = new Load(-1, -1, -1);
        public Load(long copiedBytes, long receivedBytes, float requestFps) {
            this(copiedBytes, receivedBytes, requestFps, -1);
        }
    }
    public record Window(float receiveFps, float workFps, long workPerUpdate, long timeP95Ms,
                         long queueP95Ms, long inputP95Ms, boolean pressured, Load load) {
        public Window(float receiveFps, float workFps, long workPerUpdate, long timeP95Ms,
                      long queueP95Ms, long inputP95Ms, boolean pressured) {
            this(receiveFps, workFps, workPerUpdate, timeP95Ms, queueP95Ms, inputP95Ms, pressured, Load.UNKNOWN);
        }

        boolean severe() {
            return pressured && (timeP95Ms >= 150 || queueP95Ms >= 180 || inputP95Ms >= 80);
        }

        boolean comparable(Window other) {
            if (workPerUpdate <= 0 || other.workPerUpdate <= 0) return false;
            double ratio = workPerUpdate / (double) other.workPerUpdate;
            return ratio >= .8 && ratio <= 1.25;
        }

        boolean lowerCost(Window before) {
            return !inputRegressed(before) && (less(timeP95Ms, before.timeP95Ms) || less(queueP95Ms, before.queueP95Ms)
                    || less(load.copiedBytes(), before.load.copiedBytes())
                    || less(load.applyWorkNs(), before.load.applyWorkNs()));
        }

        private boolean inputRegressed(Window before) {
            return inputP95Ms > Math.max(10, before.inputP95Ms) + 10;
        }

        private boolean comparableSource(Window before, boolean local) {
            if (!comparable(before) || receiveFps <= 0 || before.receiveFps <= 0) return false;
            if (local || load.requestFps() < 0 || before.load.requestFps() < 0) {
                double relativeRate = receiveFps / before.receiveFps;
                return relativeRate >= .8 && relativeRate <= 1.25;
            }
            return requestsHaveResponses(this) && requestsHaveResponses(before) && similarPayload(before);
        }

        private static boolean requestsHaveResponses(Window window) {
            return window.load.requestFps() > 0 && window.receiveFps >= .75f * window.load.requestFps();
        }

        private boolean similarPayload(Window before) {
            if (load.receivedBytes() <= 0 || before.load.receivedBytes() <= 0) return false;
            double ratio = (load.receivedBytes() / (double) receiveFps)
                    / (before.load.receivedBytes() / (double) before.receiveFps);
            return ratio >= .8 && ratio <= 1.25;
        }

        private boolean lowerNetworkCost(Window before) {
            return !inputRegressed(before) && (less(timeP95Ms, before.timeP95Ms) || less(queueP95Ms, before.queueP95Ms)
                    || (load.requestFps() < before.load.requestFps() - 1
                    && less(load.receivedBytes(), before.load.receivedBytes())));
        }

        private static boolean less(long after, long before) {
            return after >= 0 && before > 0 && after * 10 < before * 9;
        }
    }
    public record Adjustment(int fps, Reason reason, Effect effect) { }

    private final QualitySettings settings;
    private final Reason pressureReason;
    private final boolean local;
    private int pressureWindows, from, expectedFps;
    private long stableSince, retryAfter, changedAt;
    private Window before;

    public AdaptiveFrameRate(QualitySettings settings, Reason pressureReason) {
        this.settings = settings;
        this.pressureReason = pressureReason;
        local = pressureReason == Reason.LOCAL_RENDER_PRESSURE;
    }

    public Adjustment evaluate(int fps, int externalCap, Window sample, long now) {
        return evaluate(fps, externalCap, sample, now, true);
    }

    public Adjustment evaluate(int fps, int externalCap, Window sample, long now, boolean allowProbe) {
        if (settings.fixedFps() != 0) return hold(fps, Effect.NONE);
        if (before != null) {
            if (fps == expectedFps) return verify(fps, sample, now);
            before = null; // The traffic budget or the user superseded this change.
        }
        if (sample.pressured()) {
            stableSince = 0;
            if (now >= retryAfter) pressureWindows++;
            if ((pressureWindows >= 3 || sample.severe()) && fps > settings.mode().minimumFps
                    && now - changedAt >= COOL_DOWN_NS) {
                return change(fps, step(fps, -1), sample, now, pressureReason);
            }
            return hold(fps, Effect.NONE);
        }
        if (allowProbe) return considerProbe(fps, externalCap, sample, now);
        cancelObservation();
        return hold(fps, Effect.NONE);
    }

    public boolean verifying() { return before != null; }

    public void cancelObservation() {
        before = null;
        stableSince = 0;
        pressureWindows = 0;
    }

    public Adjustment limitForBudget(int fps, int target, Window sample, long now) {
        if (settings.fixedFps() != 0 || verifying() || target >= fps || now < retryAfter) return hold(fps, Effect.NONE);
        return change(fps, Math.max(step(fps, -1), target), sample, now, pressureReason);
    }

    private Adjustment considerProbe(int fps, int externalCap, Window sample, long now) {
        pressureWindows = 0;
        int cap = externalCap > 0 ? Math.min(externalCap, settings.cap()) : settings.cap();
        int next = Math.min(step(fps, 1), floorRate(cap));
        if (sample.receiveFps() < fps - 1 || sample.timeP95Ms() < 0) {
            stableSince = 0;
        } else if (stableSince == 0) {
            stableSince = now;
        } else if (now >= retryAfter && now - stableSince >= STABLE_NS && next > fps) {
            return change(fps, next, sample, now, Reason.RECOVERY_PROBE);
        }
        return hold(fps, Effect.NONE);
    }

    private Adjustment verify(int fps, Window sample, long now) {
        if (now - changedAt < COOL_DOWN_NS) return hold(fps, Effect.NONE);
        if (!sample.comparableSource(before, local)) {
            if (now - changedAt < VERIFY_NS) return hold(fps, Effect.NONE);
            if (fps > from) return revertProbe(now, Effect.INSUFFICIENT_EVIDENCE);
            return finish(fps, now, Effect.INSUFFICIENT_EVIDENCE, false);
        }
        if (fps > from) return verifyProbe(fps, sample, now);
        if (sample.inputRegressed(before)) return finish(fps, now, Effect.REGRESSED, false);
        boolean improved = local ? sample.lowerCost(before) : sample.lowerNetworkCost(before);
        return finish(fps, now, improved ? Effect.IMPROVED : Effect.UNCHANGED, improved);
    }

    private Adjustment verifyProbe(int fps, Window sample, long now) {
        if (sample.pressured() || sample.inputRegressed(before)
                || sample.workFps() <= before.workFps() + 1) return revertProbe(now, Effect.PROBE_REVERTED);
        return finish(fps, now, Effect.PROBE_ACCEPTED, true);
    }

    private Adjustment finish(int fps, long now, Effect effect, boolean improved) {
        before = null;
        stableSince = 0;
        if (!improved) retryAfter = now + RETRY_NS;
        return hold(fps, effect);
    }

    private Adjustment revertProbe(long now, Effect effect) {
        finish(from, now, effect, false);
        return new Adjustment(from, Reason.PROBE_REVERTED, effect);
    }

    private Adjustment change(int fps, int next, Window sample, long now, Reason reason) {
        before = sample;
        from = fps;
        expectedFps = next;
        changedAt = now;
        stableSince = 0;
        pressureWindows = 0;
        return new Adjustment(next, reason, Effect.NONE);
    }

    private static int step(int fps, int direction) {
        int index = Arrays.binarySearch(RATES, fps);
        return RATES[Math.max(0, Math.min(RATES.length - 1, index + direction))];
    }

    private static int floorRate(int cap) {
        int index = Arrays.binarySearch(RATES, cap);
        return index >= 0 ? RATES[index] : RATES[Math.max(0, -index - 2)];
    }

    private static Adjustment hold(int fps, Effect effect) {
        return new Adjustment(fps, Reason.NONE, effect);
    }
}
