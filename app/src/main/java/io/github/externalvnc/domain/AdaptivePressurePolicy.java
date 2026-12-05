package io.github.externalvnc.domain;

import io.github.externalvnc.common.FramePerformance.Bottleneck;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TrafficPressure.Level;
import java.util.ArrayList;
import java.util.List;

/** Classifies one completed window. Live queue evidence can expose a more urgent bottleneck. */
public final class AdaptivePressurePolicy {
    private AdaptivePressurePolicy() { }

    public record Assessment(List<Bottleneck> evidence, Level level) {
        public Assessment { evidence = List.copyOf(evidence); }
        public Bottleneck primary() { return evidence.get(0); }
        public Bottleneck secondary() { return evidence.size() > 1 ? evidence.get(1) : Bottleneck.UNKNOWN; }
        public Bottleneck summary() { return evidence.size() > 1 ? Bottleneck.MIXED : primary(); }
        public boolean local() {
            return evidence.contains(Bottleneck.COPY_PRESSURE) || evidence.contains(Bottleneck.UI_APPLY_PRESSURE)
                    || evidence.contains(Bottleneck.DRAW_PRESSURE);
        }
        public boolean request() {
            return evidence.contains(Bottleneck.NETWORK_WAIT) || evidence.contains(Bottleneck.DECODER_PRESSURE)
                    || (evidence.contains(Bottleneck.INPUT_PRESSURE) && !local());
        }
        public int nextNetworkCount(int previous, boolean paused) {
            return !paused && level.atLeast(Level.MODERATE) && evidence.contains(Bottleneck.NETWORK_WAIT)
                    ? Math.min(previous + 1, 3) : 0;
        }
    }

    public static Assessment assess(SessionMetrics.Sample rates, SessionMetrics.Performance times,
                                    FramePipelineProgress.Snapshot pipeline, TrafficPressure transport) {
        var evidence = new ArrayList<Bottleneck>(6);
        if (transport.inputStressed() || rates.inputWaitP95Ms() >= 40 || pipeline.inputWaitMs() >= 100)
            evidence.add(Bottleneck.INPUT_PRESSURE);
        if (transport.networkStressed() || times.payloadP95Ms() >= 100)
            evidence.add(Bottleneck.NETWORK_WAIT);
        if (transport.decoderStressed() || times.decodeP95Ms() >= 40)
            evidence.add(Bottleneck.DECODER_PRESSURE);
        outputPressure(rates, times, pipeline, evidence);
        if (evidence.isEmpty()) return new Assessment(List.of(quiet(rates, pipeline)), Level.NORMAL);
        return new Assessment(evidence, severity(rates, times, pipeline, transport));
    }

    public static long presentationOverdueMs(FramePipelineProgress.Snapshot pipeline) {
        long due = pipeline.presentationDueNs();
        return due > 0 ? Math.max(0, pipeline.ageMs(due)) : 0;
    }

    private static void outputPressure(SessionMetrics.Sample rates, SessionMetrics.Performance times,
                                       FramePipelineProgress.Snapshot pipeline, List<Bottleneck> evidence) {
        if (!pipeline.outputVisible() || pipeline.outputSwitching()) return;
        if (times.copyP95Ms() >= 8 && times.copyNs() > times.elapsedNs() / 4) evidence.add(Bottleneck.COPY_PRESSURE);
        if (rates.applyP95Ms() >= 25 || times.uiQueueP95Ms() >= 34 || presentationOverdueMs(pipeline) > 100)
            evidence.add(Bottleneck.UI_APPLY_PRESSURE);
        if (times.drawP95Ms() >= 25) evidence.add(Bottleneck.DRAW_PRESSURE);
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
