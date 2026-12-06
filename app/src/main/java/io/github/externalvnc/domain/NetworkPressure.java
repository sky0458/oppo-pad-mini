package io.github.externalvnc.domain;

import io.github.externalvnc.common.RectangleProgress;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficPressure.Level;
import io.github.externalvnc.common.TrafficPressureReason;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.domain.TrafficPressureEvaluator.Config;
import io.github.externalvnc.domain.TrafficPressureEvaluator.Signal;

/** Scores wire evidence independently of decode, copying and presentation. */
final class NetworkPressure {
    private NetworkPressure() { }

    static Signal assess(SessionMetrics.Sample sample, TransportProgress progress, RectangleProgress.Snapshot rect,
                         double periodMs, boolean decoding, Config config) {
        var payload = payloadNetwork(rect, periodMs, config);
        var read = inbound(sample, progress, periodMs, decoding, payload);
        if (progress != null && progress.writeBlockedMs() >= 250L) {
            Level level = progress.writeBlockedMs() >= 2_000L ? Level.SEVERE : Level.MODERATE;
            read = slow(read, level);
        }
        return receivedNetwork(sample, read);
    }

    private static Signal inbound(SessionMetrics.Sample sample, TransportProgress progress, double periodMs,
                                  boolean decoding, Signal initial) {
        if (progress == null || progress.messageAgeMs() <= 0 || decoding) return initial;
        if (progress.readAgeMs() >= 5_000L)
            return new Signal(Level.CRITICAL, TrafficPressureReason.MICRO_PROGRESS_TRICKLE);
        if (sample.rxBytes() <= 0) return initial;
        long age = progress.messageAgeMs();
        if (age >= 3_000L) return slow(initial, Level.SEVERE);
        if (age >= 800L) return slow(initial, Level.MODERATE);
        return age > Math.max(1.5 * periodMs, 150.0) ? slow(initial, Level.LIGHT) : initial;
    }

    private static Signal slow(Signal previous, Level observed) {
        TrafficPressureReason reason = previous.reason() == TrafficPressureReason.NONE
                ? TrafficPressureReason.SLOW_NETWORK_PROGRESS : previous.reason();
        return new Signal(max(previous.level(), observed), reason);
    }

    private static Signal payloadNetwork(RectangleProgress.Snapshot rect, double periodMs, Config config) {
        Level networkLevel = Level.NORMAL;
        TrafficPressureReason networkReason = TrafficPressureReason.NONE;
        if (rect != null && rect.active() && !rect.payloadCompleted()) {
            if (rect.isBoundedStalled(config.networkStallTimeoutNs(),
                    config.maxLargeMessageExtensionNs(), config.minActiveBytesPerSec())) {
                networkLevel = Level.CRITICAL;
                networkReason = TrafficPressureReason.MICRO_PROGRESS_TRICKLE;
            } else {
                long elapsedMs = rect.receiveElapsedMs();
                long etaMs = rect.estimatedRemainingMs();
                if (elapsedMs >= 4_000L || etaMs >= 4_000L) {
                    networkLevel = Level.SEVERE;
                    networkReason = TrafficPressureReason.LARGE_RECTANGLE_RECEIVING;
                } else if (elapsedMs >= 1_000L || etaMs >= 1_000L) {
                    networkLevel = Level.MODERATE;
                    networkReason = TrafficPressureReason.LARGE_RECTANGLE_RECEIVING;
                } else if (elapsedMs >= Math.max(2.0 * periodMs, 200.0) || etaMs >= 400L) {
                    networkLevel = Level.LIGHT;
                    networkReason = TrafficPressureReason.LARGE_RECTANGLE_RECEIVING;
                }
            }
        }
        return new Signal(networkLevel, networkReason);
    }

    private static Signal receivedNetwork(SessionMetrics.Sample sample, Signal initial) {
        Level networkLevel = initial.level();
        TrafficPressureReason networkReason = initial.reason();
        if (sample.firstByteP90Ms() >= 250L && sample.received() >= 2) {
            Level fbLvl = sample.firstByteP90Ms() >= 1_500L ? Level.SEVERE
                    : sample.firstByteP90Ms() >= 500L ? Level.MODERATE : Level.LIGHT;
            networkLevel = max(networkLevel, fbLvl);
            if (networkReason == TrafficPressureReason.NONE) networkReason = TrafficPressureReason.SLOW_NETWORK_PROGRESS;
        }

        return new Signal(networkLevel, networkReason);
    }

    private static Level max(Level first, Level second) {
        return first.ordinal() >= second.ordinal() ? first : second;
    }
}
