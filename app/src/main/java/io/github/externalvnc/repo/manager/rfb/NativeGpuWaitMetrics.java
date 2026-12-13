package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.GpuPresentationTiming;
import java.util.concurrent.atomic.AtomicLong;

/** Time from a sparse BUSY return to the next worker step, by observed blocker.
 * Record only flights which actually waited for the corresponding reason. */
final class NativeGpuWaitMetrics {
    private final Wait previous = new Wait(), standalone = new Wait(), wsi = new Wait();

    private static final class Wait {
        private final AtomicLong polls = new AtomicLong(), totalNs = new AtomicLong();
        private final NativeLatencySamples gaps = new NativeLatencySamples();

        void record(long count, long gap) {
            if (count == 0) return;
            polls.addAndGet(count);
            totalNs.addAndGet(gap);
            gaps.record(gap);
        }

        String report(String reason) {
            return " gpu" + reason + "Polls=" + polls.get()
                    + " gpu" + reason + "WakeNs=" + totalNs.get()
                    + " gpu" + reason + "WakeGap=" + gaps.summary();
        }
    }

    // All values have already passed the nonnegative timing schema check.
    private static boolean partition(long total, long first, long second, long third) {
        return first <= total && second <= total - first && total - first - second == third;
    }

    void record(long[] s) {
        long a = s[GpuPresentationTiming.PREVIOUS_POLLS], b = s[GpuPresentationTiming.STANDALONE_POLLS];
        long c = s[GpuPresentationTiming.WSI_POLLS];
        long x = s[GpuPresentationTiming.PREVIOUS_GAP], y = s[GpuPresentationTiming.STANDALONE_GAP];
        long z = s[GpuPresentationTiming.WSI_GAP];
        if (!partition(s[GpuPresentationTiming.BUSY_COUNT], a, b, c)
                || !partition(s[GpuPresentationTiming.BUSY_GAP], x, y, z)
                || a == 0 && x != 0 || b == 0 && y != 0 || c == 0 && z != 0) return;
        previous.record(a, x);
        standalone.record(b, y);
        wsi.record(c, z);
    }

    String report() {
        return " gpuWakeScope=last256WaitingFlightsPerReason"
                + previous.report("Previous") + standalone.report("Standalone") + wsi.report("Wsi");
    }
}
