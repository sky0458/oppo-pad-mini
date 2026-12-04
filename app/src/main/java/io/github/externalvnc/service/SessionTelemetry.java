package io.github.externalvnc.service;

import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.ConnectionHealth;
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
                + " decodeP50Ms=" + sample.decodeP50Ms() + " decodeP95Ms=" + sample.decodeP95Ms()
                + " applyP50Ms=" + sample.applyP50Ms() + " applyP95Ms=" + sample.applyP95Ms()
                + " inputP50Ms=" + sample.inputWaitP50Ms()
                + " encEffective=" + runtimeEncodingMode
                + " encActive=" + (enc == null || enc.activeEncodingName() == null ? "none" : enc.activeEncodingName())
                + " encRatio=" + ratio
                + " rectDecodeP95Ms=" + (enc == null ? -1 : enc.overallDecodeP95Ms())
                + " rfbRxTotal=" + (enc == null ? 0 : enc.totalRfbRxBytes())
                + " encFallback=" + encodingFallbackCount
                + " retries=" + retryAttempts + " progress=" + info.progress());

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
