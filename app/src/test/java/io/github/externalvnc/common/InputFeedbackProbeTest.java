package io.github.externalvnc.common;

import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import org.junit.Test;
import static org.junit.Assert.assertTrue;

public class InputFeedbackProbeTest {
    private static final long MS = 1_000_000L;

    @Test public void distinctKindsMatchIndependentlyAndOnlyWithNewDecodeEvidence() {
        var probe = new InputFeedbackProbe();
        probe.flushed(InputKind.KEY, 1, 1, true, 10 * MS);
        probe.flushed(InputKind.WHEEL, 1, 1, true, 20 * MS);
        probe.post(1, 1, 19 * MS, 22 * MS, PresentOutcome.draw(100)); // KEY eligible; WHEEL not yet eligible
        probe.post(1, 1, 25 * MS, 30 * MS, PresentOutcome.UNCHANGED);
        probe.post(1, 1, 25 * MS, 30 * MS, PresentOutcome.draw(0));
        probe.post(1, 1, 35 * MS, 40 * MS, PresentOutcome.draw(100));
        String result = probe.summary(40 * MS);
        assertTrue(result.contains("inputProxyMatched=2"));
        assertTrue(result.contains("inputProxyReplaced=0"));
        assertTrue(result.contains("inputProxyKEYPostSamples=1 inputProxyKEYPostP95Ms=15"));
        assertTrue(result.contains("inputProxyWHEELDecodeSamples=1 inputProxyWHEELDecodeP95Ms=5"));
        assertTrue(result.contains("inputProxyWHEELPostSamples=1 inputProxyWHEELPostP95Ms=10"));
        assertTrue(result.contains("inputFeedbackCausality=unproven"));
    }

    @Test public void idleExpiryAndPhysicalVersusTouchpadWheelEvidenceRemainDistinct() {
        var probe = new InputFeedbackProbe();
        probe.flushed(InputKind.WHEEL, 1, 1, true, MS);
        probe.post(1, 1, 3 * MS, 4 * MS, PresentOutcome.draw(100));
        probe.flushed(InputKind.TOUCHPAD_WHEEL, 1, 1, true, 10 * MS);
        probe.post(1, 1, 15 * MS, 20 * MS, PresentOutcome.draw(100));
        probe.flushed(InputKind.KEY, 1, 1, true, 30 * MS);
        String first = probe.summary(2031 * MS);
        assertTrue(first.contains("inputProxyWHEELPostSamples=1"));
        assertTrue(first.contains("inputProxyTOUCHPAD_WHEELPostSamples=1"));
        assertTrue(first.contains("inputProxyExpired=1"));
        assertTrue(first.contains("inputProxyPending=0"));
        assertTrue(probe.summary(3000 * MS).contains("inputProxyExpired=1"));
        probe.post(1, 1, 3001 * MS, 3002 * MS, PresentOutcome.draw(100));
        assertTrue(probe.summary(3002 * MS).contains("inputProxyMatched=2"));
    }

    @Test public void sameKindBurstRetainsFirstAndLatestWithoutCrossKindReplacement() {
        var probe = new InputFeedbackProbe();
        probe.flushed(InputKind.KEY, 1, 1, true, 10 * MS);
        probe.flushed(InputKind.WHEEL, 1, 1, true, 20 * MS);
        probe.flushed(InputKind.WHEEL, 1, 1, true, 100 * MS);
        probe.post(1, 1, 110 * MS, 120 * MS, PresentOutcome.draw(100));
        String result = probe.summary(120 * MS);
        assertTrue(result.contains("inputFeedbackSchema=2"));
        assertTrue(result.contains("inputProxyMatched=2"));
        assertTrue(result.contains("inputProxyReplaced=1"));
        assertTrue(result.contains("inputProxyPending=0"));
        assertTrue(result.contains("inputProxyWHEELFlushSerial=2 inputProxyWHEELReplaced=1"));
        assertTrue(result.contains("inputProxyWHEELPostSamples=1 inputProxyWHEELPostP95Ms=20"));
        assertTrue(result.contains("inputProxyWHEELFirstPostSamples=1 inputProxyWHEELFirstPostP95Ms=100"));
        assertTrue(result.contains("physicalInputToDisplay=unavailable"));
    }

    @Test public void boundedBurstAndGenerationFencePreserveAccounting() {
        var probe = new InputFeedbackProbe();
        probe.flushed(InputKind.KEY, 1, 1, true, MS);
        probe.flushed(InputKind.KEY, 1, 1, true, 1500 * MS);
        probe.flushed(InputKind.KEY, 1, 1, true, 2002 * MS);
        probe.flushed(InputKind.CLICK, 1, 1, true, 2003 * MS);
        assertTrue(probe.summary(2003 * MS).contains("inputProxyPending=2"));
        probe.flushed(InputKind.DRAG, 2, 1, true, 2004 * MS);
        probe.post(1, 1, 2005 * MS, 2006 * MS, PresentOutcome.draw(100));
        String result = probe.summary(2006 * MS);
        assertTrue(result.contains("inputProxyFlushSerial=5 inputProxyMatched=0 inputProxyReplaced=2"));
        assertTrue(result.contains("inputProxyExpired=0 inputProxyInvalidated=3 inputProxyPending=0"));
        assertTrue(result.contains("inputProxyFirstTruncated=1"));
    }

    @Test public void expiryOutputReplacementAndHiddenOutputDoNotMatch() {
        var probe = new InputFeedbackProbe();
        probe.flushed(InputKind.CLICK, 1, 1, true, MS);
        probe.post(1, 2, 2 * MS, 3 * MS, PresentOutcome.draw(100));
        probe.flushed(InputKind.KEY, 1, 2, true, 10 * MS);
        probe.post(1, 2, 2000 * MS, 2011 * MS, PresentOutcome.draw(100));
        probe.flushed(InputKind.KEY, 1, 2, true, 3000 * MS);
        probe.flushed(InputKind.DRAG, 1, 2, false, 3001 * MS);
        probe.post(1, 2, 3002 * MS, 3003 * MS, PresentOutcome.draw(100));
        String result = probe.summary(3003 * MS);
        assertTrue(result.contains("inputProxyMatched=0"));
        assertTrue(result.contains("inputProxyExpired=1"));
        assertTrue(result.contains("inputProxyInvalidated=2"));
        assertTrue(result.contains("inputProxyPending=0"));
    }
}
