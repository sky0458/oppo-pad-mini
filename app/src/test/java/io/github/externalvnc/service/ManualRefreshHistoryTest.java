package io.github.externalvnc.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class ManualRefreshHistoryTest {
    private final ManualRefreshHistory history = new ManualRefreshHistory();
    private final FramePipelineProgress progress = new FramePipelineProgress(1, () -> 0);

    @Test public void recordedTimeoutGapsCountOnlyWithIndependentEvidence() {
        for (long gapMs : new long[]{70_055, 75_605, 90_000, 90_001}) {
            history.reset();
            seed(1, 1);
            progress.recordMeaningfulInputSent(InputKind.CLICK, 20);
            progress.recordProtocolMessageCompleted(19, false);
            assertFalse(timeout(100, 30, false));
            boolean requestReconnect = timeout(100 + TimeUnit.MILLISECONDS.toNanos(gapMs), 101, false);
            if (gapMs <= 90_000) assertTrue(requestReconnect);
            else assertFalse(requestReconnect);
        }
    }

    @Test public void idleAndUnflushedAttemptsDoNotEscalate() {
        seed(4, 1);
        assertFalse(history.timedOut(null, 90, 20, false));
        assertFalse(timeout(100, 10, false));
        assertFalse(timeout(200, 100, false));
        history.reset();
        history.observe(progress.snapshot(), true);
        assertFalse(timeout(300, 0, false));
        assertFalse(timeout(400, 350, false));
        assertFalse(timeout(500, 450, true));
        assertTrue(timeout(600, 550, false));
        assertTrue(history.reconnectRequired());
    }

    @Test public void completedProtocolAndActiveMessagesPreventInteractionInference() {
        seed(1, 1);
        progress.recordMeaningfulInputSent(InputKind.KEY, 10);
        assertFalse(timeout(100, 20, false));
        progress.recordProtocolMessageCompleted(150, false);
        assertFalse(timeout(200, 160, false));
        progress.recordMessageStarted(250);
        assertFalse(timeout(300, 240, false));
        progress.recordProtocolMessageCompleted(301, false);
        progress.recordMeaningfulInputSent(InputKind.CLICK, 310);
        assertFalse(timeout(400, 320, false));
        assertTrue(timeout(500, 410, false));
    }

    @Test public void trustedNewPixelsAndNewLayoutRetireEarlierFailures() {
        seed(1, 1);
        history.observe(progress.snapshot(), true);
        assertFalse(timeout(100, 10, false));
        assertTrue(timeout(200, 110, false));
        progress.recordValidPixelDecoded(220, true, false);
        history.observe(progress.snapshot(), true);
        assertFalse(history.reconnectRequired());
        assertFalse(timeout(300, 215, false)); // Pixels arrived after the flush.
        assertFalse(timeout(400, 330, false));
        seed(2, 450);
        assertFalse(timeout(500, 460, false));
    }

    private boolean timeout(long at, long flushed, boolean pixels) {
        return history.timedOut(progress.snapshot(at), at, flushed, pixels);
    }

    private void seed(long generation, long at) {
        progress.recordGenerationChanged(generation, at);
        progress.recordValidPixelDecoded(at, true, false);
        progress.recordTrustedFrameDecoded(generation, 1, true, at);
    }
}
