package io.github.externalvnc.common;

import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import org.junit.Test;
import static org.junit.Assert.assertTrue;

public class InputFeedbackProbeTest {
    private static final long MS = 1_000_000L;

    @Test public void latestMeaningfulFlushMatchesOnlyOnePositivePostWithNewDecodeEvidence() {
        var probe = new InputFeedbackProbe();
        probe.flushed(InputKind.KEY, 1, 1, true, 10 * MS);
        probe.flushed(InputKind.WHEEL, 1, 1, true, 20 * MS);
        probe.post(1, 1, 19 * MS, 22 * MS, 100);
        probe.post(1, 1, 25 * MS, 30 * MS, 0);
        probe.post(1, 1, 25 * MS, 30 * MS, 100);
        probe.post(1, 1, 35 * MS, 40 * MS, 100);
        String result = probe.summary();
        assertTrue(result.contains("inputProxyMatched=1"));
        assertTrue(result.contains("inputProxyReplaced=1"));
        assertTrue(result.contains("inputProxyKEYPostSamples=0 inputProxyKEYPostP95Ms=-1"));
        assertTrue(result.contains("inputProxyWHEELDecodeSamples=1 inputProxyWHEELDecodeP95Ms=5"));
        assertTrue(result.contains("inputProxyWHEELPostSamples=1 inputProxyWHEELPostP95Ms=10"));
        assertTrue(result.contains("inputFeedbackCausality=unproven"));
    }

    @Test public void expiryOutputReplacementAndHiddenOutputDoNotMatch() {
        var probe = new InputFeedbackProbe();
        probe.flushed(InputKind.CLICK, 1, 1, true, MS);
        probe.post(1, 2, 2 * MS, 3 * MS, 100);
        probe.flushed(InputKind.KEY, 1, 2, true, 10 * MS);
        probe.post(1, 2, 2000 * MS, 2011 * MS, 100);
        probe.flushed(InputKind.KEY, 1, 2, true, 3000 * MS);
        probe.flushed(InputKind.DRAG, 1, 2, false, 3001 * MS);
        probe.post(1, 2, 3002 * MS, 3003 * MS, 100);
        String result = probe.summary();
        assertTrue(result.contains("inputProxyMatched=0"));
        assertTrue(result.contains("inputProxyExpired=1"));
        assertTrue(result.contains("inputProxyInvalidated=2"));
        assertTrue(result.contains("inputProxyPending=0"));
    }
}
