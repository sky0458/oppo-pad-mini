package io.github.externalvnc.domain;

import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.RectangleProgress;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TrafficPressure.Level;
import io.github.externalvnc.common.TrafficPressure.Type;
import io.github.externalvnc.common.TrafficPressureReason;
import io.github.externalvnc.common.TransportProgress;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java multi-dimensional transport pressure evaluator (FR-04).
 *
 * <p>Strictly separates network reception, pure pixel decoding, local rendering, and input backlog.
 * Never treats low RX Mbps alone as congestion (static desktop or high compression ratios stay
 * {@link Level#NORMAL}). All thresholds live centrally in {@link Config} and are injectable for tests.
 */
public final class TrafficPressureEvaluator {
    public record Config(
            long evaluationIntervalNs,
            int degradeConfirmWindows,
            int stableConfirmWindows,
            long normalCooldownNs,
            long encodingSwitchCooldownNs,
            long upgradeStableWindowNs,
            long networkStallTimeoutNs,
            long maxLargeMessageExtensionNs,
            long minActiveBytesPerSec) {

        public static Config defaults() {
            return new Config(
                    TimeUnit.SECONDS.toNanos(2),
                    2,
                    5,
                    TimeUnit.SECONDS.toNanos(15),
                    TimeUnit.SECONDS.toNanos(60),
                    TimeUnit.SECONDS.toNanos(40),
                    TimeUnit.SECONDS.toNanos(15),
                    TimeUnit.SECONDS.toNanos(60),
                    512L);
        }
    }

    private final Config config;
    private int consecutiveStressedWindows;
    private int consecutiveStableWindows;
    private long stableSinceNs;
    private TrafficPressure last = TrafficPressure.initial();

    public TrafficPressureEvaluator() {
        this(Config.defaults());
    }

    public TrafficPressureEvaluator(Config config) {
        this.config = config == null ? Config.defaults() : config;
    }

    public Config config() { return config; }
    public TrafficPressure last() { return last; }

    public void reset() {
        consecutiveStressedWindows = 0;
        consecutiveStableWindows = 0;
        stableSinceNs = 0L;
        last = TrafficPressure.initial();
    }

    /** Evaluates one completed 2-second window together with live pipeline and rectangle progress. */
    public TrafficPressure evaluate(SessionMetrics.Sample sample,
                                    EncodingStatistics encodingStats,
                                    TransportProgress transportProgress,
                                    FramePipelineProgress.Snapshot pipeline,
                                    int targetFps,
                                    long nowNs) {
        if (sample == null || sample.elapsedNs() <= 0L) {
            last = new TrafficPressure(Type.UNKNOWN, Level.NORMAL, TrafficPressureReason.INSUFFICIENT_SAMPLES,
                    false, false, false, false, 0, 0, false, false, nowNs);
            return last;
        }

        double periodMs = 1000.0 / Math.max(1, targetFps);
        RectangleProgress.Snapshot rect = pipeline == null ? null : pipeline.rectangle();

        // --- 1. Network pressure (explicitly never triggered by low RX Mbps or post-payload CPU decode!) ---
        Level networkLevel = Level.NORMAL;
        TrafficPressureReason networkReason = TrafficPressureReason.NONE;
        boolean rectReceivingPayload = rect != null && rect.active() && !rect.payloadCompleted();
        boolean rectPureDecoding = rect != null && rect.active() && rect.payloadCompleted();
        if (rectReceivingPayload) {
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
        if (transportProgress != null && transportProgress.messageAgeMs() > 0L && !rectPureDecoding) {
            long msgAge = transportProgress.messageAgeMs();
            long readAge = transportProgress.readAgeMs();
            if (readAge >= 5_000L) {
                networkLevel = max(networkLevel, Level.CRITICAL);
                networkReason = TrafficPressureReason.MICRO_PROGRESS_TRICKLE;
            } else if (msgAge >= 3_000L && sample.rxBytes() > 0L) {
                networkLevel = max(networkLevel, Level.SEVERE);
                if (networkReason == TrafficPressureReason.NONE) networkReason = TrafficPressureReason.SLOW_NETWORK_PROGRESS;
            } else if (msgAge >= 800L && sample.rxBytes() > 0L) {
                networkLevel = max(networkLevel, Level.MODERATE);
                if (networkReason == TrafficPressureReason.NONE) networkReason = TrafficPressureReason.SLOW_NETWORK_PROGRESS;
            } else if (msgAge > Math.max(1.5 * periodMs, 150.0) && sample.rxBytes() > 0L) {
                networkLevel = max(networkLevel, Level.LIGHT);
                if (networkReason == TrafficPressureReason.NONE) networkReason = TrafficPressureReason.SLOW_NETWORK_PROGRESS;
            }
        }
        if (transportProgress != null && transportProgress.writeBlockedMs() >= 250L) {
            Level writeLvl = transportProgress.writeBlockedMs() >= 2_000L ? Level.SEVERE : Level.MODERATE;
            networkLevel = max(networkLevel, writeLvl);
            if (networkReason == TrafficPressureReason.NONE) networkReason = TrafficPressureReason.SLOW_NETWORK_PROGRESS;
        }
        if (sample.firstByteP90Ms() >= 250L && sample.received() >= 2) {
            Level fbLvl = sample.firstByteP90Ms() >= 1_500L ? Level.SEVERE
                    : sample.firstByteP90Ms() >= 500L ? Level.MODERATE : Level.LIGHT;
            networkLevel = max(networkLevel, fbLvl);
            if (networkReason == TrafficPressureReason.NONE) networkReason = TrafficPressureReason.SLOW_NETWORK_PROGRESS;
        }

        // --- 2. Pure decoder pressure (FR-10 / BUG-10: NEVER subtract unrelated percentiles!) ---
        Level decoderLevel = Level.NORMAL;
        long pureDecodeMs = encodingStats != null && encodingStats.overallDecodeP95Ms() >= 0L
                ? encodingStats.overallDecodeP95Ms()
                : -1L;
        if (rectPureDecoding) {
            long activeDecodeMs = rect.decodeElapsedMs();
            if (activeDecodeMs > pureDecodeMs) pureDecodeMs = activeDecodeMs;
        }
        if (pureDecodeMs >= 0L && (sample.received() >= 2 || rectPureDecoding)) {
            if (pureDecodeMs >= 250L) decoderLevel = Level.CRITICAL;
            else if (pureDecodeMs >= 120L) decoderLevel = Level.SEVERE;
            else if (pureDecodeMs >= Math.max(1.5 * periodMs, 60.0)) decoderLevel = Level.MODERATE;
            else if (pureDecodeMs >= Math.max(1.1 * periodMs, 35.0)) decoderLevel = Level.LIGHT;
        }

        // --- 3. Local render pressure ---
        Level renderLevel = Level.NORMAL;
        TrafficPressureReason renderReason = TrafficPressureReason.NONE;
        boolean agePressure = sample.renderPeak() >= 3
                && sample.peakRenderAgeMs() > Math.max(2.0 * periodMs, 100.0);
        if (sample.collapsedFrames() >= 2 || (agePressure && sample.renderPeak() >= 4)) {
            renderLevel = Level.SEVERE;
            renderReason = TrafficPressureReason.RENDER_QUEUE_BACKLOG;
        } else if (sample.collapsedFrames() > 0 || agePressure) {
            renderLevel = Level.MODERATE;
            renderReason = TrafficPressureReason.RENDER_QUEUE_BACKLOG;
        } else if (sample.applyP90Ms() > 0.7 * periodMs && sample.applied() >= 2) {
            renderLevel = sample.applyP90Ms() > 1.5 * periodMs ? Level.MODERATE : Level.LIGHT;
            renderReason = TrafficPressureReason.APPLY_OR_DRAW_LAG;
        }
        if (pipeline != null && pipeline.outputVisible() && !pipeline.outputSwitching()) {
            long drawLagMs = pipeline.appliedSequence() > pipeline.drawnSequence()
                    ? pipeline.ageMs(pipeline.drawLagSinceNs()) : -1L;
            if (drawLagMs >= 2_000L) {
                renderLevel = max(renderLevel, Level.SEVERE);
                renderReason = TrafficPressureReason.APPLY_OR_DRAW_LAG;
            } else if (drawLagMs >= 500L) {
                renderLevel = max(renderLevel, Level.MODERATE);
                renderReason = TrafficPressureReason.APPLY_OR_DRAW_LAG;
            }
        }

        // --- 4. Input backlog pressure ---
        Level inputLevel = Level.NORMAL;
        if (sample.inputAgeMs() >= 1_000L || sample.inputWaitP95Ms() >= 1_000L) {
            inputLevel = Level.CRITICAL;
        } else if (sample.inputAgeMs() >= 300L || sample.inputWaitP95Ms() >= 300L || sample.inputPeak() >= 64) {
            inputLevel = Level.SEVERE;
        } else if (sample.inputAgeMs() > 150L || sample.inputWaitP95Ms() > 150L || sample.inputWaitP90Ms() > 150L) {
            inputLevel = Level.MODERATE;
        } else if (sample.inputDepth() >= 16 || sample.inputWaitP95Ms() >= 100L) {
            inputLevel = Level.LIGHT;
        }

        boolean net = networkLevel != Level.NORMAL;
        boolean dec = decoderLevel != Level.NORMAL;
        boolean ren = renderLevel != Level.NORMAL;
        boolean inp = inputLevel != Level.NORMAL;
        int stressedCount = (net ? 1 : 0) + (dec ? 1 : 0) + (ren ? 1 : 0) + (inp ? 1 : 0);

        // Static desktop or quiet high-compression desktop: zero stress!
        if (stressedCount == 0) {
            consecutiveStressedWindows = 0;
            if (sample.received() == 0 && sample.inputDepth() == 0 && (rect == null || !rect.active())) {
                // Static desktop stays cleanly NORMAL without inflating upgrade probes needlessly,
                // yet still counts as stable if we were waiting to confirm stability.
                if (stableSinceNs == 0L) stableSinceNs = nowNs;
                consecutiveStableWindows++;
                boolean upgradeReady = consecutiveStableWindows >= config.stableConfirmWindows()
                        && nowNs - stableSinceNs >= config.upgradeStableWindowNs();
                last = new TrafficPressure(Type.NONE, Level.NORMAL, TrafficPressureReason.STATIC_OR_IDLE,
                        false, false, false, false, 0, consecutiveStableWindows, false, upgradeReady, nowNs);
                return last;
            }
            if (stableSinceNs == 0L) stableSinceNs = nowNs;
            consecutiveStableWindows++;
            boolean upgradeReady = consecutiveStableWindows >= config.stableConfirmWindows()
                    && nowNs - stableSinceNs >= config.upgradeStableWindowNs();
            last = new TrafficPressure(Type.NONE, Level.NORMAL, TrafficPressureReason.NONE,
                    false, false, false, false, 0, consecutiveStableWindows, false, upgradeReady, nowNs);
            return last;
        }

        consecutiveStableWindows = 0;
        stableSinceNs = 0L;
        consecutiveStressedWindows++;
        Level overallLevel = max(max(networkLevel, decoderLevel), max(renderLevel, inputLevel));
        Type type;
        TrafficPressureReason primaryReason;
        if (stressedCount >= 2) {
            type = Type.MIXED_PRESSURE;
            primaryReason = TrafficPressureReason.MULTI_DIMENSION_STRESS;
        } else if (inp) {
            type = Type.INPUT_PRESSURE;
            primaryReason = TrafficPressureReason.INPUT_QUEUE_BACKLOG;
        } else if (net) {
            type = Type.NETWORK_PRESSURE;
            primaryReason = networkReason;
        } else if (dec) {
            type = Type.DECODER_PRESSURE;
            primaryReason = TrafficPressureReason.DECODE_LATENCY_HIGH;
        } else {
            type = Type.RENDER_PRESSURE;
            primaryReason = renderReason;
        }
        boolean degradeConfirmed = consecutiveStressedWindows >= config.degradeConfirmWindows()
                || overallLevel == Level.CRITICAL;

        last = new TrafficPressure(type, overallLevel, primaryReason, net, dec, ren, inp,
                consecutiveStressedWindows, 0, degradeConfirmed, false, nowNs);
        return last;
    }

    private static Level max(Level a, Level b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }
}
