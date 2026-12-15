package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AdaptiveRateDecision.Result;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class NetworkRateScopeTest {
    @Test public void routeChangeCannotStrandAnUnverifiedRequestRate() {
        var h = new Harness();
        h.beginVerification();
        assertEquals(Result.VERIFYING, h.rates.decision().result());
        assertEquals(20, h.request);
        h.routeChanged();
        assertEquals(30, h.request);
        assertEquals(Result.CANCELLED, h.rates.decision().result());
        assertEquals(30, h.rates.decision().effectiveFps());
    }

    @Test public void routeChangeDoesNotOverwriteNewerUserRate() {
        var h = new Harness();
        h.beginVerification();
        h.request = 15;
        h.routeChanged();
        assertEquals(15, h.request);
        assertEquals(Result.CANCELLED, h.rates.decision().result());
        assertEquals(15, h.rates.decision().effectiveFps());
    }

    @Test public void routeChangePreservesAConfirmedRate() {
        var h = new Harness();
        h.beginVerification();
        for (int i = 0; i < 6 && h.rates.verifying(); i++) h.window(2);
        assertEquals(Result.IMPROVED, h.rates.decision().result());
        h.routeChanged();
        assertEquals(20, h.request);
        assertEquals(Result.IMPROVED, h.rates.decision().result());
    }

    @Test public void routeChangeReportsActualRateWhenRollbackCannotReachOwner() {
        var h = new Harness();
        h.beginVerification();
        int[] attempts = {0};
        int effective = h.rates.cancelNetworkProbe(30, h.request, (local, adjustment) -> {
            assertFalse(local);
            assertEquals(30, adjustment.fps());
            assertEquals(io.github.externalvnc.domain.AdaptiveQualityController.Reason.PROBE_REVERTED,
                    adjustment.reason());
            attempts[0]++;
            return false;
        });
        assertEquals(20, effective);
        assertEquals(20, h.rates.decision().effectiveFps());
        assertEquals(Result.CANCELLED, h.rates.decision().result());
        assertFalse(h.rates.verifying());
        assertEquals(20, h.rates.cancelNetworkProbe(30, h.request, (local, adjustment) -> {
            throw new AssertionError("A cancelled rollback must not run again");
        }));
        assertEquals(1, attempts[0]);
    }

    private static final class Harness {
        static final long MS = TimeUnit.MILLISECONDS.toNanos(1);
        final AtomicLong clock = new AtomicLong(1_000 * MS);
        final SessionMetrics metrics = new SessionMetrics(clock::get);
        final FramePipelineProgress pipeline = new FramePipelineProgress(1, clock::get);
        final SessionFrameRates rates = new SessionFrameRates();
        long drawn;
        int request = 30;

        Harness() {
            pipeline.recordOutputState(FramePipelineProgress.OutputType.PAD, 1, true, false, clock.get());
            rates.reset(QualitySettings.DEFAULT, 0);
        }

        void beginVerification() {
            for (int round = 0; round < 4 && request == 30; round++) window(125);
            assertTrue(rates.verifying());
        }

        void window(long decode) {
            for (int i = 0; i < request * 2; i++) {
                metrics.received(2 * MS, 2 * MS, 20);
                metrics.requested(false);
                metrics.read(200);
                metrics.decodedRectangle(0, 100, 200, 200, 2 * MS, decode * MS);
                metrics.applied(3 * MS);
                metrics.drawn(1, ++drawn);
                metrics.timings().recordStage(SessionMetrics.Stage.DRAW, 2 * MS);
                metrics.timings().recordStage(SessionMetrics.Stage.DECODE_TO_DRAW, 5 * MS);
            }
            clock.addAndGet(2_000 * MS);
            rates.evaluate(metrics, pipeline, clock.get(), true, new SessionFrameRates.Limits(30, request, 30), this::adjust);
        }

        private boolean adjust(boolean local, io.github.externalvnc.domain.AdaptiveFrameRate.Adjustment change) {
            if (local) return false;
            request = change.fps();
            return true;
        }

        void routeChanged() {
            rates.cancelNetworkProbe(30, request, this::adjust);
        }
    }
}
