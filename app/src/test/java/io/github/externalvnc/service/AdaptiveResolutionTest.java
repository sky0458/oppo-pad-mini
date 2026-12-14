package io.github.externalvnc.service;

import io.github.externalvnc.common.QualifiedResolution;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.RemoteResolution.Phase;
import io.github.externalvnc.common.RemoteResolution.Size;
import io.github.externalvnc.common.ResolutionQualification;
import io.github.externalvnc.common.SessionMetrics;
import java.util.ArrayList;
import org.junit.Test;
import static org.junit.Assert.*;

public class AdaptiveResolutionTest {
    private static final long WINDOW = 2_000_000_000L;
    private static final Size ORIGINAL = new Size(3840, 2160);
    private static final String PROOF = new ResolutionQualification(
            ResolutionQualification.endpointKey("test.invalid", 5900), true, 8, 0, ORIGINAL, 3).encode();

    private long now = 1, sequence;
    private final SessionMetrics metrics = new SessionMetrics(() -> now);
    private final Host host = new Host();
    private QualifiedResolution connection = host;
    private boolean ready = true, smooth = true;
    private final AdaptiveResolution adaptive = new AdaptiveResolution(() -> connection, () -> ready, () -> smooth);

    @Test public void threeActivePressureWindowsDownshiftAndOptOutRestoresOnce() {
        smooth = false;
        assertFalse(adaptive.enable(PROOF));
        smooth = true;
        assertFalse(adaptive.enable("invalid"));
        assertTrue(adaptive.enable(PROOF));
        for (int i = 0; i < 4; i++) window(false, true);
        assertTrue(host.changes.isEmpty());
        window(true, true);
        window(true, true);
        assertTrue(host.changes.isEmpty());
        window(true, true);
        assertEquals(ResolutionQualification.QHD, host.current);
        adaptive.stop();
        adaptive.update(now, metrics);
        adaptive.update(now, metrics);
        assertEquals(ORIGINAL, host.current);
        assertEquals(2, host.changes.size());
        assertFalse(adaptive.enabled());
    }

    @Test public void stableActiveWindowsRestoreAndAReplacementTransportDisables() {
        assertTrue(adaptive.enable(PROOF));
        for (int i = 0; i < 3; i++) window(true, true);
        assertEquals(ResolutionQualification.QHD, host.current);
        for (int i = 0; i < 29; i++) window(true, false);
        assertEquals(1, host.changes.size());
        window(true, false);
        assertEquals(ORIGINAL, host.current);
        connection = QualifiedResolution.UNAVAILABLE;
        window(true, true);
        assertFalse(adaptive.enabled());
    }

    private void window(boolean video, boolean slow) {
        for (int i = 0; i < (video ? 120 : 3); i++) {
            long ns = slow ? 23_000_000L : 1_000_000L;
            metrics.received(ns, 0, video ? 50 : 1);
            metrics.decodedRectangle(0, 100_000, 1, 4, ns, ns);
            metrics.drawn(1, ++sequence);
        }
        now += WINDOW;
        adaptive.update(now, metrics);
    }

    private static final class Host implements QualifiedResolution {
        final ArrayList<Size> changes = new ArrayList<>();
        Size current = ORIGINAL;
        @Override public boolean enable(ResolutionQualification proof) { return proof != null; }
        @Override public boolean change(boolean lower, boolean restore) {
            current = lower ? ResolutionQualification.QHD : ORIGINAL;
            changes.add(current);
            return true;
        }
        @Override public RemoteResolution status() {
            return new RemoteResolution(Phase.EFFECTIVE, current, ORIGINAL);
        }
    }
}
