package io.github.externalvnc.service;

import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.AdaptiveRateDecision;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.FramePerformance;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.InputDiagnostics;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.ConnectionHealth;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.domain.AdaptivePressurePolicy.Assessment;
import io.github.externalvnc.domain.DisplayScopeController;
import io.github.externalvnc.domain.TrafficEstimator;
import java.util.Locale;

/**
 * Formats and rate-limits periodic diagnostic telemetry ({@code QUALITY}, {@code TRAFFIC},
 * {@code TRAFFIC_PRESSURE}) emitted by {@link SessionService} (FR-11).
 */
final class SessionTelemetry {
    private static final long LOG_INTERVAL_NS = 2_000_000_000L;

    @FunctionalInterface
    interface Logger {
        void log(LogLevel level, String category, String message);
    }

    private SessionTelemetry() { }

    static void logDisplayCompletion(Logger log, io.github.externalvnc.common.DisplaySwitchCommand action, long generation) {
        var wire = action.wire();
        log.log(LogLevel.DEBUG, "DISPLAY_SCOPE", "action=DISPLAY_SWITCH_COMPLETE token="
                + action.identity().operationToken() + " claimedNs=" + wire.claimedAtNs() + " sentNs=" + wire.sinceNs()
                + " layoutGeneration=" + generation + " appliedGeneration=" + generation);
    }

    static SessionService.AdaptiveStatus adaptiveStatus(Assessment pressure, AdaptiveRateDecision decision) {
        return new SessionService.AdaptiveStatus(pressure.primary(), pressure.secondary(), pressure.level(), decision);
    }

    static void logAdaptiveRestriction(Logger log, AdaptiveRateDecision.Axis axis, AdaptiveRateDecision.Restriction previous,
                                       AdaptiveRateDecision.Restriction current, Assessment pressure) {
        log.log(LogLevel.INFO, "ADAPTIVE_LIMIT", "axis=" + axis + " observedPressure=" + pressure.level()
                + " currentDriver=" + pressure.primary() + " secondary=" + pressure.secondary()
                + " previous=" + previous + " current=" + current
                + " nextEvaluation=" + (current == null ? "settled_comparable_window" : "retry_after_and_comparable_window"));
    }

    static void logAdaptiveRate(Logger log, AdaptiveRateDecision decision) {
        String event = switch (decision.result()) {
            case VERIFYING -> "ADAPTIVE_ACTION";
            case PROBE_REVERTED -> "ADAPTIVE_ROLLBACK";
            case CANCELLED -> "ADAPTIVE_HOLD";
            default -> "ADAPTIVE_VERIFY";
        };
        log.log(decision.result() == AdaptiveRateDecision.Result.REGRESSED ? LogLevel.WARN : LogLevel.INFO, event,
                "axis=" + decision.axis() + " before=" + decision.before() + " target=" + decision.target()
                        + " reason=" + decision.reason() + " result=" + decision.result()
                        + " trigger=" + decision.observation().trigger()
                        + " beforeCost=" + decision.observation().beforeCost()
                        + " observedCost=" + decision.observation().observedCost()
                        + " token=" + decision.identity().operationToken()
                        + " frameGeneration=" + decision.identity().frame().frameGeneration()
                        + " outputGeneration=" + decision.identity().output().outputGeneration());
    }

    record TransportSample(long epoch, SessionMetrics.Sample sample, TransportProgress progress,
                           EncodingStatistics encoding, FramePipelineProgress.Snapshot pipeline,
                           boolean reconnecting, boolean inputCongested,
                           long receivedBytes, long sentBytes) {
        static final TransportSample EMPTY = new TransportSample(0, null, null, null, null, false, false, 0, 0);
    }

    static TransportSample sample(long epoch, SessionMetrics metrics, FramePipelineProgress pipeline,
                                  TransportProgress progress, boolean reconnecting, boolean inputCongested,
                                  int fallbackCount) {
        metrics.setEncodingFallbackCount(fallbackCount);
        return new TransportSample(epoch, metrics.snapshot(false), progress, metrics.encodingSnapshot(false),
                pipeline.snapshot(), reconnecting, inputCongested, metrics.totalRfbRxBytes(), metrics.totalRfbTxBytes());
    }

    static TrafficEstimate traffic(boolean connected, TransportSample sample, TrafficEstimator estimates) {
        return estimates.estimate(connected && sample != TransportSample.EMPTY, sample.epoch(), sample.sample(),
                sample.receivedBytes(), sample.sentBytes());
    }

    static void publishPerformance(FrameDeliveryCoordinator target, SessionService.TransportStatus info,
                                   FramePerformance performance, QualitySettings quality, EncodingMode runtimeEncoding,
                                   int encodingFallbacks, long now, Logger logger, InputDiagnostics input) {
        SessionMetrics.Sample sample = info.sample();
        if (sample == null) return;
        target.observer.onPerformance(sample.receiveFps(), sample.firstByteP90Ms(), sample.decodeP90Ms());
        long previous = target.lastLogNs();
        long next = maybeEmitPeriodicLogs(now, previous, info, quality.mode(), info.health(), info.sync(), info.targetFps(),
                runtimeEncoding, encodingFallbacks, info.retryAttempt(), logger);
        if (next != previous && performance != null) {
            var decoder = info.encodingStats() == null ? null : info.encodingStats().mvs();
            long decoderBytes = decoder == null ? -1 : decoder.estimatedMemoryBytes();
            logger.log(LogLevel.DEBUG, "FRAME_PERFORMANCE", performance
                    + " mvsDecoderEstimatedBytes=" + decoderBytes
                    + presentationRateReport(quality, info.targetFps(), performance.stages().presentation().targetFps()));
        }
        if (next != previous && input != null) {
            logger.log(LogLevel.DEBUG, "INPUT_PERFORMANCE", input.summary());
            String retained = input.retainedSummary();
            if (retained != null) logger.log(LogLevel.DEBUG, "INPUT_ACTIVITY", retained);
        }
        target.setLastLogNs(next);
    }

    /** Configuration and target at report time; scheduler limit at the existing
     * performance snapshot. Neither is measured Post FPS or physical display FPS. */
    static String presentationRateReport(QualitySettings quality, int target, int sampledLimit) {
        return " configuredPresentationFixedFps=" + quality.fixedFps()
                + " configuredPresentationMaximumFps=" + quality.maximumFps()
                + " configuredPresentationAutoCapFps=" + quality.cap()
                + " presentationTargetFps=" + target
                + " sampledEffectivePresentationLimitFps=" + sampledLimit;
    }

    static boolean handleGeometry(DisplayScopeController scope, SessionTrafficOrchestrator traffic, int w, int h,
                                  Long activeDisplay, long logicalId, long epoch, long generation,
                                  long outputGeneration, long now, Logger logger) {
        if (!scope.onServerGeometry(w, h, activeDisplay)) return false;
        var status = scope.status();
        traffic.onDisplayScopeConfirmed(status, logicalId, epoch, generation, outputGeneration, now);
        logger.log(LogLevel.INFO, "DISPLAY_SCOPE", String.format(Locale.ROOT,
                "action=CONFIRMED mode=%s displayId=%s area=%d baseline=%d reductionPct=%.1f",
                status.mode(), status.activeDisplayId(), status.serverAreaPixels(),
                status.baselineAllDisplaysAreaPixels(), status.areaReductionPercent()));
        return true;
    }

    private static String liveness(TransportProgress progress, ConnectionHealth health) {
        return progress == null ? "UNKNOWN" : progress.liveness(health).name();
    }

    static long maybeEmitPeriodicLogs(long nowNs, long lastLogNs,
                                      SessionService.TransportStatus info,
                                      QualityMode qualityMode,
                                      ConnectionHealth health,
                                      FrameSyncState sync,
                                      int targetFps,
                                      EncodingMode runtimeEncodingMode,
                                      int encodingFallbackCount,
                                      int retryAttempts,
                                      Logger logger) {
        if (info == null || info.sample() == null || nowNs - lastLogNs < LOG_INTERVAL_NS) {
            return lastLogNs;
        }
        SessionMetrics.Sample sample = info.sample();
        EncodingStatistics enc = info.encodingStats();
        String ratio = enc == null || Double.isNaN(enc.overallCompressionRatio())
                ? "n/a" : String.format(Locale.ROOT, "%.2f", enc.overallCompressionRatio());
        logger.log(LogLevel.DEBUG, "QUALITY", "Sample mode=" + qualityMode
                + " health=" + health + " sync=" + sync
                + " target=" + targetFps + " rxFps=" + sample.receiveFps()
                + " applyFps=" + sample.applyFps() + " drawFps=" + sample.drawFps()
                + " rxMbps=" + sample.rxMbps() + " txMbps=" + sample.txMbps()
                + " ordinary=" + sample.requests() + " full=" + sample.fullRequests()
                + " firstByteP90Ms=" + sample.firstByteP90Ms() + " decodeP90Ms=" + sample.decodeP90Ms()
                + " renderDepth=" + sample.renderDepth() + " renderPeak=" + sample.renderPeak()
                + " renderAgeMs=" + sample.renderAgeMs()
                + " dirtyPct=" + sample.dirtyPercent() + " collapsed=" + sample.collapsedFrames()
                + " applyP90Ms=" + sample.applyP90Ms()
                + " inputDepth=" + sample.inputDepth() + " inputAgeMs=" + sample.inputAgeMs()
                + " inputPeak=" + sample.inputPeak() + " inputP90Ms=" + sample.inputWaitP90Ms()
                + " inputP95Ms=" + sample.inputWaitP95Ms() + " sendP90Ms=" + sample.sendP90Ms()
                + " decodeScope=rectangleSum decodeP50Ms=" + sample.decodeP50Ms() + " decodeP95Ms=" + sample.decodeP95Ms()
                + " applyP50Ms=" + sample.applyP50Ms() + " applyP95Ms=" + sample.applyP95Ms()
                + " inputP50Ms=" + sample.inputWaitP50Ms()
                + " encEffective=" + runtimeEncodingMode
                + " encActive=" + (enc == null || enc.activeEncodingName() == null ? "none" : enc.activeEncodingName())
                + " encRatio=" + ratio
                + " rectDecodeP95Ms=" + (enc == null ? -1 : enc.overallDecodeP95Ms())
                + " rfbRxTotal=" + (enc == null ? 0 : enc.totalRfbRxBytes())
                + " encFallback=" + encodingFallbackCount
                + " retries=" + retryAttempts + " liveness="
                + liveness(info.progress(), health)
                + " progress=" + info.progress());

        TrafficEstimate traffic = info.traffic();
        if (traffic != null && traffic.isValidSample()) {
            logger.log(LogLevel.DEBUG, "TRAFFIC", String.format(Locale.ROOT,
                    "rxMbps=%.3f txMbps=%.3f estMBMin=%.2f estMBHour=%.1f windowMs=%d sessionRx=%d sessionTx=%d",
                    traffic.rxMbps(), traffic.txMbps(), traffic.estimatedMbPerMin(),
                    traffic.estimatedMbPerHour(), traffic.windowMs(),
                    traffic.sessionRxBytes(), traffic.sessionTxBytes()));
        }
        TrafficControlStatus tcStatus = info.trafficControl();
        if (tcStatus != null) {
            var pr = tcStatus.pressure();
            logger.log(LogLevel.DEBUG, "TRAFFIC_PRESSURE",
                    "state=" + tcStatus.state() + " type=" + pr.type() + " level=" + pr.level()
                            + " reason=" + pr.primaryReason()
                            + " net=" + pr.networkStressed() + " dec=" + pr.decoderStressed()
                            + " ren=" + pr.renderStressed() + " inp=" + pr.inputStressed()
                            + " pushMode=" + tcStatus.applePush().mode()
                            + " displayScope=" + tcStatus.displayScope().mode());
        }
        return nowNs;
    }
}
