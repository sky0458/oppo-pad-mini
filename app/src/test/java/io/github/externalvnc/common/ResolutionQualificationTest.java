package io.github.externalvnc.common;

import io.github.externalvnc.common.RemoteResolution.Size;
import org.junit.Test;
import static org.junit.Assert.*;

public class ResolutionQualificationTest {
    @Test public void sameScreenModesAreStepwiseAndReversible() {
        var original = new Size(3840, 2160);
        var proof = new ResolutionQualification(ResolutionQualification.endpointKey("Mac.local", 5900),
                true, -1, 42, original, 3);
        assertEquals(proof, ResolutionQualification.parse(proof.encode()));
        var qhd = ResolutionQualification.QHD;
        var fhd = ResolutionQualification.FHD;
        assertEquals(qhd, proof.step(original, true));
        assertEquals(fhd, proof.step(qhd, true));
        assertEquals(qhd, proof.step(fhd, false));
        assertEquals(original, proof.step(qhd, false));
        assertNull(proof.step(new Size(1920, 1200), true));
        assertNull(proof.step(fhd, true));
    }

    @Test public void malformedProofAndNonReducingSizesAreRejected() {
        assertNull(ResolutionQualification.parse(null));
        assertNull(ResolutionQualification.parse("EVNC1.bad"));
        String id = ResolutionQualification.endpointKey("mac.local", 5900);
        assertNotEquals(id, ResolutionQualification.endpointKey("mac.local", 5901));
        assertNull(ResolutionQualification.parse("EVNC1." + id + ".A.1.1.1920.1080.2"));
        assertNull(ResolutionQualification.parse("EVNC1." + id + ".A.1.1.65535.65535.3"));
        assertNull(ResolutionQualification.parse("EVNC1." + id + ".A.1.1.3840.2160.0"));
    }
}
