package io.github.externalvnc.controller;

import org.junit.Test;
import static org.junit.Assert.*;

public class VulkanSurfaceAdmissionTest {
    @Test public void onlyMatchingProofReleasesReservation() {
        var admission = new VulkanSurfaceAdmission();
        var first = admission.tryClaim();
        assertNotNull(first);
        assertNull(admission.tryClaim());
        assertTrue(first.releaseProven());
        var second = admission.tryClaim();
        assertNotNull(second);
        assertFalse(first.releaseProven());
        assertNull(admission.tryClaim());
        assertTrue(second.releaseProven());
    }

    @Test public void unprovenOpenOrCloseRetainsAdmission() {
        var admission = new VulkanSurfaceAdmission();
        assertNotNull(admission.tryClaim());
        for (int attempt = 0; attempt < 10; attempt++) assertNull(admission.tryClaim());
    }
}
