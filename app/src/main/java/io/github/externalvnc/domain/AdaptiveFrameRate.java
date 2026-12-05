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

    public enum Effect { NONE, IMPROVED, UNCHANGED, INSUFFICIENT_EVIDENCE, PROBE_ACCEPTED, PROBE_REVERTED }
    public record Window(float receiveFps, float workFps, long workPerUpdate, long timeP95Ms,
                         long queueP95Ms, long inputP95Ms, boolean pressured) {
        boolean severe() {
            return pressured && (timeP95Ms >= 150 || queueP95Ms >= 180 || inputP95Ms >= 80);
        }

        boolean comparable(Window other) {
            if (workPerUpdate <= 0 || other.workPerUpdate <= 0) return false;
            double ratio = workPerUpdate / (double) other.workPerUpdate;
            return ratio >= .8 && ratio <= 1.25;
        }

        boolean lowerCost(Window before) {
            return inputP95Ms <= Math.max(10, before.inputP95Ms) + 10
                    && (less(timeP95Ms, before.timeP95Ms) || less(queueP95Ms, before.queueP95Ms)
                    || (!pressured && before.pressured && workFps < before.workFps - 1));
        }

        private static boolean less(long after, long before) {
            return after >= 0 && before > 0 && after * 10 < before * 9;
        }
    }
    public record Adjustment(int fps, Reason reason, Effect effect) { }

    private final QualitySettings settings;
    private final Reason pressureReason;
    private int pressureWindows, from, expectedFps;
    private long stableSince, retryAfter, changedAt;
    private Window before;

    public AdaptiveFrameRate(QualitySettings settings, Reason pressureReason) {
        this.settings = settings;
        this.pressureReason = pressureReason;
    }

    public Adjustment evaluate(int fps, int externalCap, Window sample, long now) {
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
        return considerProbe(fps, externalCap, sample, now);
    }

    public boolean verifying() { return before != null; }

    private Adjustment considerProbe(int fps, int externalCap, Window sample, long now) {
        pressureWindows = 0;
        int cap = externalCap > 0 ? Math.min(externalCap, settings.cap()) : settings.cap();
        if (sample.receiveFps() < fps - 1 || sample.timeP95Ms() < 0) {
            stableSince = 0;
        } else if (stableSince == 0) {
            stableSince = now;
        } else if (now >= retryAfter && now - stableSince >= STABLE_NS && fps < cap) {
            return change(fps, Math.min(step(fps, 1), cap), sample, now, Reason.RECOVERY_PROBE);
        }
        return hold(fps, Effect.NONE);
    }

    private Adjustment verify(int fps, Window sample, long now) {
        if (now - changedAt < COOL_DOWN_NS) return hold(fps, Effect.NONE);
        boolean comparable = sample.comparable(before);
        if (!comparable) {
            if (now - changedAt < VERIFY_NS) return hold(fps, Effect.NONE);
            if (fps > from) return revertProbe(now, Effect.INSUFFICIENT_EVIDENCE);
            return finish(fps, now, Effect.INSUFFICIENT_EVIDENCE, false);
        }
        if (fps > from) {
            if (sample.pressured() || sample.inputP95Ms() > Math.max(10, before.inputP95Ms()) + 10
                    || sample.workFps() <= before.workFps() + 1) return revertProbe(now, Effect.PROBE_REVERTED);
            return finish(fps, now, Effect.PROBE_ACCEPTED, true);
        }
        boolean improved = sample.lowerCost(before);
        return finish(fps, now, improved ? Effect.IMPROVED : Effect.UNCHANGED, improved);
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

    private static Adjustment hold(int fps, Effect effect) {
        return new Adjustment(fps, Reason.NONE, effect);
    }
}
