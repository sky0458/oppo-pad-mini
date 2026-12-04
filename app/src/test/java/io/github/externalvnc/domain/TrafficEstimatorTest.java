package io.github.externalvnc.domain;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficEstimate;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/**
 * Deterministic unit tests for FR-01 and FR-02 traffic estimation and cumulative byte accounting
 * (UT-01 through UT-10).
 */
public class TrafficEstimatorTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    @Test public void ut01_oneMbpsEqualsSevenPointFiveDecimalMbPerMin() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        SessionMetrics metrics = new SessionMetrics(clock::get);
        TrafficEstimator estimator = new TrafficEstimator();

        // 1 Mbps = 1,000,000 bits/s = 125,000 B/s. Over 10 seconds -> 1,250,000 bytes.
        for (int s = 0; s < 10; s++) {
            metrics.read(125_000);
            clock.addAndGet(SEC);
        }
        TrafficEstimate est = estimator.estimate(true, 1L, metrics.snapshot(false),
                metrics.totalRfbRxBytes(), metrics.totalRfbTxBytes());
        assertEquals(TrafficEstimate.State.ACTIVE, est.state());
        assertEquals(1.0, est.rxMbps(), 0.001);
        assertEquals(0.0, est.txMbps(), 0.001);
        assertEquals(7.5, est.estimatedMbPerMin(), 0.01);
        assertEquals(450.0, est.estimatedMbPerHour(), 0.1);
    }

    @Test public void ut02_rxPlusTxBidirectionalCalculation() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        SessionMetrics metrics = new SessionMetrics(clock::get);
        TrafficEstimator estimator = new TrafficEstimator();

        // 100,000 B/s RX + 25,000 B/s TX = 125,000 B/s = 7.5 MB/min over 10s
        for (int s = 0; s < 10; s++) {
            metrics.read(100_000);
            metrics.written(25_000);
            clock.addAndGet(SEC);
        }
        TrafficEstimate est = estimator.estimate(true, 1L, metrics.snapshot(false),
                metrics.totalRfbRxBytes(), metrics.totalRfbTxBytes());
        assertEquals(0.8, est.rxMbps(), 0.001);
        assertEquals(0.2, est.txMbps(), 0.001);
        assertEquals(7.5, est.estimatedMbPerMin(), 0.01);
        assertEquals(1_000_000L, est.sessionRxBytes());
        assertEquals(250_000L, est.sessionTxBytes());
        assertEquals(1_250_000L, est.sessionTotalBytes());
    }

    @Test public void ut03_incompleteSlidingWindowUsesRealElapsedDuration() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        SessionMetrics metrics = new SessionMetrics(clock::get);
        TrafficEstimator estimator = new TrafficEstimator();

        // Advance 7.5 seconds (incomplete 20s ring + partial 2s bucket): 750,000 bytes => 100,000 B/s => 6.0 MB/min
        metrics.read(500_000);
        clock.addAndGet(5 * SEC);
        metrics.read(250_000);
        clock.addAndGet(2_500_000_000L);

        TrafficEstimate est = estimator.estimate(true, 1L, metrics.snapshot(false),
                metrics.totalRfbRxBytes(), metrics.totalRfbTxBytes());
        assertEquals(TrafficEstimate.State.ACTIVE, est.state());
        assertEquals(7_500L, est.windowMs());
        assertEquals(6.0, est.estimatedMbPerMin(), 0.01);
    }

    @Test public void ut04_insufficientSampleUnderFiveSecondsShowsCollectingNotZero() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        SessionMetrics metrics = new SessionMetrics(clock::get);
        TrafficEstimator estimator = new TrafficEstimator();

        metrics.read(50_000);
        clock.addAndGet(4_900_000_000L);
        TrafficEstimate est = estimator.estimate(true, 1L, metrics.snapshot(false),
                metrics.totalRfbRxBytes(), metrics.totalRfbTxBytes());
        assertEquals(TrafficEstimate.State.COLLECTING, est.state());
        assertFalse(est.isValidSample());
        assertFalse(est.isConfirmedZero());
        assertEquals(50_000L, est.sessionRxBytes());
    }

    @Test public void ut05_staticDesktopConfirmedZeroAndSubKilobyteDistinguished() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        SessionMetrics metrics = new SessionMetrics(clock::get);
        TrafficEstimator estimator = new TrafficEstimator();

        // 10s of complete silence -> confirmed 0 KB/min
        clock.addAndGet(10 * SEC);
        TrafficEstimate zeroEst = estimator.estimate(true, 1L, metrics.snapshot(false),
                metrics.totalRfbRxBytes(), metrics.totalRfbTxBytes());
        assertEquals(TrafficEstimate.State.ACTIVE, zeroEst.state());
        assertTrue(zeroEst.isConfirmedZero());
        assertEquals(0.0, zeroEst.estimatedMbPerMin(), 0.0);

        // 100 bytes over 10s -> 600 B/min = 0.0006 MB/min -> non-zero sub-kilobyte
        metrics.read(100);
        TrafficEstimate tinyEst = estimator.estimate(true, 1L, metrics.snapshot(false),
                metrics.totalRfbRxBytes(), metrics.totalRfbTxBytes());
        assertFalse(tinyEst.isConfirmedZero());
        assertTrue(tinyEst.isSubKilobytePerMin());
    }

    @Test public void ut06_highThroughputDecimalUnitsMbAndGbPerHour() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        SessionMetrics metrics = new SessionMetrics(clock::get);
        TrafficEstimator estimator = new TrafficEstimator();

        // 50 Mbps = 6,250,000 B/s -> 375.0 MB/min -> 22,500 MB/h (22.50 GB/h)
        for (int s = 0; s < 6; s++) {
            metrics.read(6_250_000);
            clock.addAndGet(SEC);
        }
        TrafficEstimate est = estimator.estimate(true, 1L, metrics.snapshot(false),
                metrics.totalRfbRxBytes(), metrics.totalRfbTxBytes());
        assertEquals(375.0, est.estimatedMbPerMin(), 0.1);
        assertEquals(22_500.0, est.estimatedMbPerHour(), 1.0);
    }

    @Test public void ut07And08And09_reconnectResetsWindowPreservesSessionTotalAndIdempotentCommit() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        TrafficEstimator estimator = new TrafficEstimator();

        // Transport epoch 1 transfers 2,000,000 RX + 100,000 TX over 10s
        SessionMetrics m1 = new SessionMetrics(clock::get);
        m1.read(2_000_000);
        m1.written(100_000);
        clock.addAndGet(10 * SEC);
        TrafficEstimate e1 = estimator.estimate(true, 1L, m1.snapshot(false),
                m1.totalRfbRxBytes(), m1.totalRfbTxBytes());
        assertEquals(TrafficEstimate.State.ACTIVE, e1.state());
        assertEquals(2_100_000L, e1.sessionTotalBytes());

        // Disconnect / duplicate disconnect callback commits epoch 1 STRICTLY ONCE (UT-09)
        estimator.commitTransportTotals(1L, m1.totalRfbRxBytes(), m1.totalRfbTxBytes());
        estimator.commitTransportTotals(1L, m1.totalRfbRxBytes(), m1.totalRfbTxBytes());
        TrafficEstimate paused = estimator.estimate(false, 1L, m1.snapshot(false),
                m1.totalRfbRxBytes(), m1.totalRfbTxBytes());
        assertEquals(TrafficEstimate.State.PAUSED, paused.state());
        assertEquals(2_000_000L, paused.sessionRxBytes());
        assertEquals(100_000L, paused.sessionTxBytes());

        // Epoch 2 starts fresh window (< 5s -> COLLECTING, UT-07), preserves cumulative totals (UT-08)
        SessionMetrics m2 = new SessionMetrics(clock::get);
        m2.read(500_000);
        clock.addAndGet(2 * SEC);
        TrafficEstimate e2Collecting = estimator.estimate(true, 2L, m2.snapshot(false),
                m2.totalRfbRxBytes(), m2.totalRfbTxBytes());
        assertEquals(TrafficEstimate.State.COLLECTING, e2Collecting.state());
        assertEquals(2_500_000L, e2Collecting.sessionRxBytes());
        assertEquals(100_000L, e2Collecting.sessionTxBytes());

        // New logical session resets cumulative totals to 0
        estimator.resetForNewLogicalSession();
        TrafficEstimate fresh = estimator.estimate(false, 0L, null, 0L, 0L);
        assertEquals(0L, fresh.sessionTotalBytes());
    }

    @Test public void ut10_inProgressLargeRectangleSocketReadsCountImmediatelyBeforeDecodeCompletes() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        SessionMetrics metrics = new SessionMetrics(clock::get);
        TrafficEstimator estimator = new TrafficEstimator();

        // Simulate SocketProgress reading chunks of an unfinished large rectangle (0 completed frames/rects!)
        for (int s = 0; s < 6; s++) {
            metrics.read(200_000);
            clock.addAndGet(SEC);
        }
        SessionMetrics.Sample sample = metrics.snapshot(false);
        assertEquals("0 rectangles/frames completed yet", 0, sample.received());
        TrafficEstimate est = estimator.estimate(true, 1L, sample,
                metrics.totalRfbRxBytes(), metrics.totalRfbTxBytes());
        assertEquals(TrafficEstimate.State.ACTIVE, est.state());
        // 200,000 B/s * 60 / 1,000,000 = 12.0 MB/min
        assertEquals(12.0, est.estimatedMbPerMin(), 0.05);
    }

    @Test public void absentWindowRetainsTrafficWithoutInventingAZeroSample() {
        TrafficEstimator estimator = new TrafficEstimator();
        estimator.resetForNewLogicalSession(5L);
        estimator.commitTransportTotals(5L, 0L, 9_000L, 1_000L);
        estimator.commitTransportTotals(5L, 1L, 32L, 8L);
        TrafficEstimate result = estimator.estimate(true, 2L, null, 170L, 20L);
        assertEquals(TrafficEstimate.State.COLLECTING, result.state());
        assertEquals(0, result.windowMs());
        assertEquals(230L, result.sessionTotalBytes());
        assertFalse(result.isConfirmedZero());
    }
}
