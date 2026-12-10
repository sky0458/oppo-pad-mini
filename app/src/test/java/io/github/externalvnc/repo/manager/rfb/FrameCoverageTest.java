package io.github.externalvnc.repo.manager.rfb;

import org.junit.Test;
import static org.junit.Assert.*;

public class FrameCoverageTest {
    @Test public void copyOfUnknownSourceCannotEstablishACompleteSeed() {
        FrameCoverage coverage = new FrameCoverage(4, 2);
        int[] pixels = {9, 0, 0, 0, 5, 6, 7, 8};
        coverage.mark(0, 1, 4, 1);
        coverage.mark(0, 0, 1, 1);
        coverage.copy(0, 0, 1, 0, 3, 1, pixels);
        assertFalse(coverage.complete());
        assertArrayEquals(new int[]{9, 9, 0, 0, 5, 6, 7, 8}, pixels);
        coverage.copy(2, 1, 2, 0, 2, 1, pixels);
        assertTrue(coverage.complete());
        assertArrayEquals(new int[]{9, 9, 7, 8, 5, 6, 7, 8}, pixels);
    }
}
