package io.github.externalvnc.repo.manager.rfb;

import org.junit.Test;
import static org.junit.Assert.*;

public class FrameUpdateEvidenceTest {
    @Test public void decoderWorkExcludesWaitsAndDoesNotCrossGeometryChanges() {
        var evidence = new FrameUpdateEvidence();
        evidence.timed(1, 2_000_000);
        assertFalse(evidence.snapshot(1).hasPixels());
        evidence.timed(1, 3_000_000);
        evidence.observe(1, 64, 500_000_000, 1, true);
        evidence.timed(1, -1);
        var first = evidence.snapshot(1);
        assertEquals(5_000_000, first.decodeNs());
        assertEquals(500_000_000, first.decodedAtNs());
        assertTrue(first.mvs());
        evidence.timed(2, 1_000_000);
        var second = evidence.snapshot(2);
        assertFalse(second.hasPixels());
        assertFalse(second.mvs());
        assertEquals(1_000_000, second.decodeNs());
        assertEquals(0, evidence.snapshot(3).decodeNs());
    }
}
