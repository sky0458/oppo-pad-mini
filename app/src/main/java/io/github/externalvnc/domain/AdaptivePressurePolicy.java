package io.github.externalvnc.domain;

import io.github.externalvnc.common.FramePerformance.Bottleneck;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TrafficPressure.Level;
import io.github.externalvnc.common.TrafficPressure.Type;
import io.github.externalvnc.common.TrafficPressureReason;
import java.util.ArrayList;
import java.util.List;

/** Classifies one completed window. Live queue evidence can expose a more urgent bottleneck. */
public final class AdaptivePressurePolicy {
    private AdaptivePressurePolicy() { }

    public record Assessment(List<Bottleneck> evidence, Level level, TrafficPressure traffic) {
        public Assessment(List<Bottleneck> evidence, Level level) { this(evidence, level, TrafficPressure.initial()); }
        public Assessment { evidence = List.copyOf(evidence); }
        public Bottleneck primary() { return evidence.get(0); }
        public Bottleneck secondary() { return evidence.size() > 1 ? evidence.get(1) : Bottleneck.UNKNOWN; }
        public Bottleneck summary() { return evidence.size() > 1 ? Bottleneck.MIXED : primary(); }
        public boolean local() {
            return evidence.contains(Bottleneck.FRAMEBUFFER_LOCK) || evidence.contains(Bottleneck.COPY_PRESSURE)
                    || evidence.contains(Bottleneck.UI_APPLY_PRESSURE)
                    || evidence.contains(Bottleneck.DRAW_PRESSURE)
                    || evidence.contains(Bottleneck.NATIVE_PRESENTATION_PRESSURE);
        }
        public boolean request() {
            return evidence.contains(Bottleneck.NETWORK_WAIT) || evidence.contains(Bottleneck.DECODER_PRESSURE)
                    || (evidence.contains(Bottleneck.INPUT_PRESSURE) && !local());
        }
        public int nextNetworkCount(int previous, boolean paused) {
            return !paused && level.atLeast(Level.MODERATE) && evidence.contains(Bottleneck.NETWORK_WAIT)
                    ? Math.min(previous + 1, 3) : 0;
        }

        Assessment withTraffic(TrafficPressure value) { return new Assessment(evidence, level, value); }
    }

    public static Assessment assess(SessionMetrics.Sample rates, SessionMetrics.Performance times,
                                    FramePipelineProgress.Snapshot pipeline, TrafficPressure transport) {
        return assess(rates, times, pipeline, transport, 30, 30);
    }

    static Assessment assess(SessionMetrics.Sample rates, SessionMetrics.Performance times,
                             FramePipelineProgress.Snapshot pipeline, TrafficPressure transport,
                             int requestFps, int presentationFps) {
        double requestPeriod = 1000.0 / Math.max(1, requestFps);
        var evidence = new ArrayList<Bottleneck>(6);
        if (transport.inputStressed() || rates.inputWaitP95Ms() >= 40 || pipeline.inputWaitMs() >= 100)
            evidence.add(Bottleneck.INPUT_PRESSURE);
        if (transport.networkStressed() || times.payloadP95Ms() >= Math.max(100, requestPeriod * 2))
            evidence.add(Bottleneck.NETWORK_WAIT);
        if (transport.decoderStressed() || times.decodeP95Ms() >= Math.max(40, requestPeriod))
            evidence.add(Bottleneck.DECODER_PRESSURE);
        outputPressure(rates, times, pipeline, transport.renderStressed(), presentationFps, evidence);
        if (evidence.isEmpty()) return new Assessment(List.of(quiet(rates, pipeline)), Level.NORMAL, transport);
        var stages = new Assessment(evidence, severity(rates, times, pipeline, transport), transport);
        return stages.withTraffic(combine(stages, transport));
    }

    public static long presentationOverdueMs(FramePipelineProgress.Snapshot pipeline) {
        long due = pipeline.presentationDueNs();
        return due > 0 ? Math.max(0, pipeline.ageMs(due)) : 0;
    }

    private static void outputPressure(SessionMetrics.Sample rates, SessionMetrics.Performance times,
                                       FramePipelineProgress.Snapshot pipeline, boolean queued, int fps, List<Bottleneck> evidence) {
        if (!pipeline.outputVisible() || pipeline.outputSwitching()) return;
        double period = 1000.0 / Math.max(1, fps);
        double copyBudget = Math.max(8, period / 4);
        if (Math.max(times.captureWaitP95Ms(), times.readerWaitP95Ms()) >= copyBudget)
            evidence.add(Bottleneck.FRAMEBUFFER_LOCK);
        if (Math.max(times.copyP95Ms(), times.planP95Ms()) >= copyBudget
                && times.copyNs() + times.planWorkNs() > times.elapsedNs() / 4) evidence.add(Bottleneck.COPY_PRESSURE);
        presentationPressure(rates, times, pipeline, queued, period, evidence);
    }

    private static void presentationPressure(SessionMetrics.Sample rates, SessionMetrics.Performance times,
                                             FramePipelineProgress.Snapshot pipeline, boolean queued,
                                             double period, List<Bottleneck> evidence) {
        boolean uiQueue = times.uiQueueP95Ms() >= Math.min(120, period);
        boolean apply = queued || rates.applyP95Ms() >= Math.min(100, period * .75)
                || presentationOverdueMs(pipeline) > 100;
        boolean draw = times.drawP95Ms() >= Math.min(100, period * .75);
        if (pipeline.nativePixelCommitSourceSequence() > 0) {
            // Native Apply and Draw are aliases of the same worker Post,
            // not independent UI thread stages.
            if (uiQueue) evidence.add(Bottleneck.UI_APPLY_PRESSURE);
            if ((apply || draw) && !NativePresentationCapacity.proven(rates, times, pipeline, period))
                evidence.add(Bottleneck.NATIVE_PRESENTATION_PRESSURE);
        } else {
            if (apply || uiQueue) evidence.add(Bottleneck.UI_APPLY_PRESSURE);
            if (draw) evidence.add(Bottleneck.DRAW_PRESSURE);
        }
    }

    private static TrafficPressure combine(Assessment assessment, TrafficPressure original) {
        var evidence = assessment.evidence();
        boolean input = evidence.contains(Bottleneck.INPUT_PRESSURE);
        boolean net = evidence.contains(Bottleneck.NETWORK_WAIT);
        boolean decode = evidence.contains(Bottleneck.DECODER_PRESSURE);
        boolean render = assessment.local();
        int count = (input ? 1 : 0) + (net ? 1 : 0) + (decode ? 1 : 0) + (render ? 1 : 0);
        Type type = dominantType(count, input, net, decode);
        TrafficPressureReason reason = type == original.type() ? original.primaryReason() : switch (type) {
            case INPUT_PRESSURE -> TrafficPressureReason.INPUT_QUEUE_BACKLOG;
            case NETWORK_PRESSURE -> TrafficPressureReason.SLOW_NETWORK_PROGRESS;
            case DECODER_PRESSURE -> TrafficPressureReason.DECODE_LATENCY_HIGH;
            case MIXED_PRESSURE -> TrafficPressureReason.MULTI_DIMENSION_STRESS;
            default -> TrafficPressureReason.APPLY_OR_DRAW_LAG;
        };
        return new TrafficPressure(type, assessment.level(), reason, net, decode, render, input,
                0, 0, false, false, original.evaluatedAtNs());
    }

    static Type dominantType(int count, boolean input, boolean network, boolean decoder) {
        if (count >= 2) return Type.MIXED_PRESSURE;
        if (input) return Type.INPUT_PRESSURE;
        if (network) return Type.NETWORK_PRESSURE;
        return decoder ? Type.DECODER_PRESSURE : Type.RENDER_PRESSURE;
    }

    private static Bottleneck quiet(SessionMetrics.Sample rates, FramePipelineProgress.Snapshot pipeline) {
        if (rates.receiveFps() < 0) return Bottleneck.UNKNOWN;
        if (rates.received() == 0 && pipeline.framebufferComplete()) return Bottleneck.IDLE;
        return rates.applied() > 0 && rates.drawn() > 0 ? Bottleneck.NORMAL : Bottleneck.UNKNOWN;
    }

    private static Level severity(SessionMetrics.Sample rates, SessionMetrics.Performance times,
                                  FramePipelineProgress.Snapshot pipeline, TrafficPressure transport) {
        if (transport.level().atLeast(Level.SEVERE)) return transport.level();
        if (rates.inputWaitP95Ms() >= 80 || presentationOverdueMs(pipeline) >= 180
                || rates.applyP95Ms() >= 150 || times.uiQueueP95Ms() >= 180 || times.decodeP95Ms() >= 150
                || times.payloadP95Ms() >= 180) return Level.SEVERE;
        return Level.MODERATE;
    }
}
