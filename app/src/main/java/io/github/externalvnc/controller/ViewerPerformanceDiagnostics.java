package io.github.externalvnc.controller;

import android.content.Context;
import io.github.externalvnc.R;
import io.github.externalvnc.common.FramePerformance;
import io.github.externalvnc.common.SessionMetrics;

final class ViewerPerformanceDiagnostics {
    private ViewerPerformanceDiagnostics() { }

    static void append(Context context, StringBuilder text, FramePerformance performance,
                       SessionMetrics.Sample sample) {
        if (performance == null) return;
        var stages = performance.stages();
        double copyRate = stages.elapsedNs() > 0 ? stages.copyBytes() * 1000.0 / stages.elapsedNs() : -1;
        text.append('\n').append(context.getString(R.string.frame_performance_bottleneck,
                context.getString(label(performance.bottleneck()))));
        text.append('\n').append(context.getString(R.string.frame_performance_stages,
                millis(context, stages.payloadP95Ms()), millis(context, stages.decodeP95Ms()),
                millis(context, sample == null ? -1 : sample.applyP95Ms()),
                millis(context, stages.uiQueueP95Ms()), millis(context, stages.drawP95Ms())));
        text.append('\n').append(context.getString(R.string.frame_performance_copy,
                millis(context, stages.copyP95Ms()),
                copyRate < 0 ? context.getString(R.string.quality_unknown)
                        : context.getString(R.string.frame_performance_copy_rate, copyRate),
                stages.fullCopies()));
        text.append('\n').append(context.getString(R.string.frame_performance_pending,
                millis(context, performance.queuedAgeMs()), performance.dirtyPixels(),
                millis(context, performance.plannedWaitMs()), millis(context, performance.overdueMs())));
        text.append('\n').append(context.getString(R.string.frame_performance_sequence,
                performance.trustedSequence(), performance.appliedSequence(), performance.drawnSequence(),
                millis(context, stages.decodeToDrawP95Ms())));
    }

    private static String millis(Context context, long value) {
        return value < 0 ? context.getString(R.string.quality_unknown)
                : context.getString(R.string.frame_performance_ms, value);
    }

    private static int label(FramePerformance.Bottleneck bottleneck) {
        return switch (bottleneck) {
            case NORMAL -> R.string.frame_performance_normal;
            case IDLE -> R.string.quality_idle;
            case NETWORK_WAIT -> R.string.frame_performance_network;
            case DECODER_PRESSURE -> R.string.frame_performance_decode;
            case COPY_PRESSURE -> R.string.frame_performance_copying;
            case UI_APPLY_PRESSURE -> R.string.frame_performance_applying;
            case DRAW_PRESSURE -> R.string.frame_performance_drawing;
            case MEMORY_PRESSURE -> R.string.frame_performance_memory;
            case INPUT_PRESSURE -> R.string.frame_performance_input;
            case MIXED -> R.string.frame_performance_mixed;
            case UNKNOWN -> R.string.quality_unknown;
        };
    }
}
