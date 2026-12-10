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

    record Signal(Level level, TrafficPressureReason reason) { }

    /** Compatibility entry for callers that have sample rates and transport progress only. */
    public TrafficPressure evaluate(SessionMetrics.Sample sample, EncodingStatistics encodingStats,
                                    TransportProgress transportProgress, FramePipelineProgress.Snapshot pipeline,
                                    int targetFps, long nowNs) {
        return track(raw(sample, encodingStats, transportProgress, pipeline, targetFps, targetFps, nowNs), nowNs);
    }

    public AdaptivePressurePolicy.Assessment assess(SessionMetrics.ControlWindow window, EncodingStatistics encodings,
                                                     TransportProgress progress, FramePipelineProgress.Snapshot pipeline,
                                                     int requestFps, int presentationFps, long nowNs) {
        var rates = window.rates();
        var raw = raw(rates, encodings, progress, pipeline, requestFps, presentationFps, nowNs);
        var detailed = AdaptivePressurePolicy.assess(rates, window.stages(), pipeline, raw, requestFps, presentationFps);
        return detailed.withTraffic(track(detailed.traffic(), nowNs));
    }

    private TrafficPressure raw(SessionMetrics.Sample sample, EncodingStatistics encodingStats, TransportProgress progress,
                                FramePipelineProgress.Snapshot pipeline, int requestFps, int presentationFps, long now) {
        if (sample == null || sample.elapsedNs() <= 0L)
            return signal(Type.UNKNOWN, Level.NORMAL, TrafficPressureReason.INSUFFICIENT_SAMPLES, now);
        double requestPeriod = 1000.0 / Math.max(1, requestFps);
        double presentationPeriod = 1000.0 / Math.max(1, presentationFps);
        RectangleProgress.Snapshot rect = pipeline == null ? null : pipeline.rectangle();
        boolean decoding = rect != null && rect.active() && rect.payloadCompleted();
        Signal network = NetworkPressure.assess(sample, progress, rect, requestPeriod, decoding, config);
        Level decoder = decoder(sample, encodingStats, rect, decoding, requestPeriod);
        Signal render = drawLag(pipeline, render(sample, presentationPeriod));
        return combine(network, decoder, render, input(sample), sample, rect, now);
    }

    private static Level decoder(SessionMetrics.Sample sample, EncodingStatistics encodingStats,
                                 RectangleProgress.Snapshot rect, boolean rectPureDecoding, double periodMs) {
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

        return decoderLevel;
    }

    private static Signal render(SessionMetrics.Sample sample, double periodMs) {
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
        return new Signal(renderLevel, renderReason);
    }

    private static Signal drawLag(FramePipelineProgress.Snapshot pipeline, Signal initial) {
        Level renderLevel = initial.level();
        TrafficPressureReason renderReason = initial.reason();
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

        return new Signal(renderLevel, renderReason);
    }

    private static Level input(SessionMetrics.Sample sample) {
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

        return inputLevel;
    }

    private static TrafficPressure combine(Signal network, Level decoder, Signal render, Level input,
                                           SessionMetrics.Sample sample, RectangleProgress.Snapshot rect, long now) {
        boolean net = network.level() != Level.NORMAL;
        boolean dec = decoder != Level.NORMAL;
        boolean ren = render.level() != Level.NORMAL;
        boolean inp = input != Level.NORMAL;
        int count = (net ? 1 : 0) + (dec ? 1 : 0) + (ren ? 1 : 0) + (inp ? 1 : 0);
        if (count == 0) return quiet(sample, rect, now);
        Level level = max(max(network.level(), decoder), max(render.level(), input));
        Type type = AdaptivePressurePolicy.dominantType(count, inp, net, dec);
        TrafficPressureReason reason = switch (type) {
            case MIXED_PRESSURE -> TrafficPressureReason.MULTI_DIMENSION_STRESS;
            case INPUT_PRESSURE -> TrafficPressureReason.INPUT_QUEUE_BACKLOG;
            case NETWORK_PRESSURE -> network.reason();
            case DECODER_PRESSURE -> TrafficPressureReason.DECODE_LATENCY_HIGH;
            default -> render.reason();
        };
        return new TrafficPressure(type, level, reason, net, dec, ren, inp, 0, 0, false, false, now);
    }

    private static TrafficPressure quiet(SessionMetrics.Sample sample, RectangleProgress.Snapshot rect, long now) {
        boolean idle = sample.received() == 0 && sample.inputDepth() == 0 && (rect == null || !rect.active());
        return signal(Type.NONE, Level.NORMAL, idle ? TrafficPressureReason.STATIC_OR_IDLE : TrafficPressureReason.NONE, now);
    }

    private static TrafficPressure signal(Type type, Level level, TrafficPressureReason reason, long now) {
        return new TrafficPressure(type, level, reason, false, false, false, false, 0, 0, false, false, now);
    }

    private TrafficPressure track(TrafficPressure pressure, long now) {
        if (pressure.type() == Type.UNKNOWN) {
            last = pressure;
            return last;
        }
        if (pressure.isStressed()) {
            consecutiveStableWindows = 0;
            stableSinceNs = 0L;
            consecutiveStressedWindows++;
        } else {
            consecutiveStressedWindows = 0;
            if (stableSinceNs == 0L) stableSinceNs = now;
            consecutiveStableWindows++;
        }
        boolean degrade = consecutiveStressedWindows >= config.degradeConfirmWindows() || pressure.level() == Level.CRITICAL;
        boolean upgrade = consecutiveStableWindows >= config.stableConfirmWindows()
                && now - stableSinceNs >= config.upgradeStableWindowNs();
        last = new TrafficPressure(pressure.type(), pressure.level(), pressure.primaryReason(),
                pressure.networkStressed(), pressure.decoderStressed(), pressure.renderStressed(), pressure.inputStressed(),
                consecutiveStressedWindows, consecutiveStableWindows, degrade, upgrade, now);
        return last;
    }

    private static Level max(Level a, Level b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }
}
