package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.ResolutionEvidence.Admission;
import io.github.externalvnc.common.RemoteResolution.Phase;
import io.github.externalvnc.common.RemoteResolution.Size;
import io.github.externalvnc.repo.manager.rfb.AppleDisplayProtocol.ExtendedDesktopSizePayload;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

public class RfbResolutionTest {
    private static final int WIDTH = 16, HEIGHT = 12;
    private static final int NEXT_WIDTH = 20, NEXT_HEIGHT = 18;
    private static final int SCREEN = 42, FLAGS = 7;
    private final Observer events = new Observer();
    private final AtomicBoolean verified = new AtomicBoolean(true);
    private final RfbResolution adapter = new RfbResolution(new SessionIdentity(3, 5), events, verified::get);

    @Test public void qualifiedScreenChecksCoverageGenerationFlagsAndCurrentMode() {
        var original = new Size(3840, 2160);
        var target = new Size(2560, 1440);
        var proof = new io.github.externalvnc.common.ResolutionQualification("scope", true, SCREEN, FLAGS,
                original, 1);
        assertNull(adapter.layoutKey(1, 3840, 2160));
        announce(1, 3840, 2160);
        assertNull(adapter.layoutKey(2, 3840, 2160));
        assertNull(adapter.layoutKey(1, 3840, 1440));
        assertNull(adapter.layoutKey(1, 2560, 2160));
        adapter.response(0, 0, layout(1, SCREEN, FLAGS, 8, 3840, 2160), 3840, 2160, 1, 1);
        assertNull(adapter.layoutKey(1, 3840, 2160));
        adapter.response(0, 0, layout(1, SCREEN, FLAGS + 1, 0, 3840, 2160), 3840, 2160, 1, 2);
        assertNull(adapter.queueQualified(proof, 1, original, target, 3));
        announce(2, 1920, 1080);
        assertNull(adapter.queueQualified(proof, 2, new Size(1920, 1080), target, 4));
        adapter.response(0, 0, layout(2, SCREEN, FLAGS, 0, 3840, 2160), 3840, 2160, 3, 5);
        assertNull(adapter.layoutKey(3, 3840, 2160));
        adapter.response(0, 0, new ExtendedDesktopSizePayload(1, SCREEN, FLAGS, List.of()),
                3840, 2160, 4, 6);
        assertNull(adapter.layoutKey(4, 3840, 2160));
    }

    @Test public void qualifiedModeRequiresVerifiedSizeAndTheCurrentScreen() {
        verified.set(false);
        var proof = new io.github.externalvnc.common.ResolutionQualification("scope", true, SCREEN, FLAGS,
                new Size(3840, 2160), 1);
        announce(1, 3840, 2160);
        assertFalse(adapter.supported());
        assertNull(adapter.queueQualified(proof, 1, proof.original(), new Size(1920, 1080), 1));
        var resize = adapter.queueQualified(proof, 1, proof.original(), new Size(2560, 1440), 2);
        assertNotNull(resize);
        adapter.response(0, 0, layout(1, SCREEN + 1, FLAGS, 0, 3840, 2160), 3840, 2160, 1, 3);
        assertFalse(adapter.claim(resize, 1, 4));
        assertNull(adapter.queueQualified(proof, 1, proof.original(), new Size(2560, 1440), 5));
    }

    @Test public void advertisedGeometryAloneDoesNotAuthorizeChangingTheServer() {
        verified.set(false);
        assertEquals(Phase.UNAVAILABLE, adapter.status().phase());
        assertNull(adapter.restorable(1));
        announce(1, WIDTH, HEIGHT);
        assertFalse(adapter.supported());
        assertEquals(Phase.UNVERIFIED, adapter.status().phase());
        assertNull(adapter.queue(1, WIDTH, HEIGHT, NEXT_WIDTH, NEXT_HEIGHT, 1));
        assertTrue(adapter.status().verifiedModes().isEmpty());
        assertTrue(events.support.isEmpty());
        verified.set(true);
        assertTrue(adapter.supported());
        adapter.independentGeometry(2);
        assertFalse(adapter.supported());
        assertEquals(Phase.UNAVAILABLE, adapter.status().phase());
    }

    @Test public void unavailableScreenAndInvalidShapeNeverReachTheWriter() {
        announce(1, WIDTH, HEIGHT);
        for (int[] invalid : new int[][]{{0, 1}, {1, 0}, {65536, 1}, {1, 65536}, {4096, 4097}}) {
            assertNull(adapter.queue(1, WIDTH, HEIGHT, invalid[0], invalid[1], 1));
        }
        assertNull(adapter.queue(2, WIDTH, HEIGHT, NEXT_WIDTH, NEXT_HEIGHT, 1));
        adapter.response(0, 0, new ExtendedDesktopSizePayload(1, SCREEN, FLAGS, List.of()),
                WIDTH, HEIGHT, 1, 2);
        assertFalse(adapter.supported());
        assertEquals(List.of(true, false), events.support);
        assertNull(adapter.queue(1, WIDTH, HEIGHT, NEXT_WIDTH, NEXT_HEIGHT, 3));
    }

    @Test public void requestedLayoutNeedsAFullApplyAndIndependentLayoutClearsRestore() {
        announce(1, WIDTH, HEIGHT);
        announce(1, WIDTH, HEIGHT); // Repeated metadata retains the same binding and capability.
        var resize = requireCommand(1);
        assertEquals(SCREEN, resize.screen());
        assertEquals(FLAGS, resize.flags());
        adapter.onEnqueued(resize, true);
        assertTrue(adapter.claim(resize, 1, 2));
        assertFalse(adapter.flushed(resize, 3));
        adapter.response(1, 0, layout(1, SCREEN, FLAGS, 0, NEXT_WIDTH, NEXT_HEIGHT),
                NEXT_WIDTH, NEXT_HEIGHT, 2, 4);
        adapter.applied(1, NEXT_WIDTH, NEXT_HEIGHT);
        assertEquals(Phase.WAITING_BASELINE, adapter.status().phase());
        adapter.applied(2, NEXT_WIDTH, NEXT_HEIGHT);
        assertEquals(Phase.EFFECTIVE, adapter.status().phase());
        assertEquals(new Size(WIDTH, HEIGHT), adapter.restorable(2));

        adapter.response(2, 0, layout(1, SCREEN, FLAGS, 1, NEXT_WIDTH, NEXT_HEIGHT),
                NEXT_WIDTH, NEXT_HEIGHT, 2, 5);
        assertEquals(Phase.IDLE, adapter.status().phase());
        assertNull(adapter.restorable(2));
        adapter.response(0, 0, layout(1, SCREEN, FLAGS + 1, 1, NEXT_WIDTH, NEXT_HEIGHT),
                NEXT_WIDTH, NEXT_HEIGHT, 2, 6);
        adapter.response(0, 0, layout(1, SCREEN + 1, FLAGS + 1, 1, NEXT_WIDTH, NEXT_HEIGHT),
                NEXT_WIDTH, NEXT_HEIGHT, 2, 7);
        adapter.response(0, 0, layout(2, SCREEN + 1, FLAGS + 1, 1, NEXT_WIDTH, NEXT_HEIGHT),
                NEXT_WIDTH, NEXT_HEIGHT, 2, 8);
        assertFalse(adapter.supported());
        assertEquals(List.of(true, false), events.support);
    }

    @Test public void queueAndSendExpiryExposeDistinctResultsAndCallbacks() {
        announce(1, WIDTH, HEIGHT);
        var rejected = requireCommand(1);
        adapter.onEnqueued(rejected, false);
        assertEquals(Phase.REJECTED, adapter.status().phase());
        assertFalse(adapter.claim(rejected, 1, 2));
        int changes = events.statusChanges;
        assertFalse(adapter.expire(3));
        assertEquals(changes, events.statusChanges);

        var pending = requireCommand(1);
        assertTrue(adapter.claim(pending, 1, 4));
        assertTrue(adapter.expire(TimeUnit.SECONDS.toNanos(6)));
        assertEquals(Phase.UNCONFIRMED, adapter.status().phase());
        assertEquals(changes + 1, events.statusChanges);
    }

    @Test public void diagnosticPreflightRequiresTheCurrentFullSingleScreenLayout() {
        verified.set(false);
        Size target = new Size(NEXT_WIDTH, NEXT_HEIGHT);
        assertEquals(Admission.EXTENDED_UNOBSERVED, adapter.evidence(1, WIDTH, HEIGHT).layout());
        assertNull(adapter.queueProbe(0, 1, WIDTH, HEIGHT, target, false, 1));
        announce(1, WIDTH, HEIGHT);
        var layout = adapter.evidence(1, WIDTH, HEIGHT);
        assertEquals(Admission.READY, layout.layout());
        assertTrue(layout.observed());
        assertEquals(1, layout.screens());
        assertEquals(-1, layout.serverStatus());
        assertEquals(Admission.STALE_LAYOUT, adapter.evidence(2, WIDTH, HEIGHT).layout());
        assertEquals(Admission.SINGLE_SCREEN_REQUIRED, adapter.evidence(1, WIDTH + 1, HEIGHT).layout());
        assertEquals(Admission.SINGLE_SCREEN_REQUIRED, adapter.evidence(1, WIDTH, HEIGHT + 1).layout());
        assertNull(adapter.queueProbe(layout.revision() - 1, 1, WIDTH, HEIGHT, target, false, 1));
        assertNull(adapter.queueProbe(layout.revision(), 2, WIDTH, HEIGHT, target, false, 1));
        assertNull(adapter.queueProbe(layout.revision(), 1, WIDTH + 1, HEIGHT, target, false, 1));
        assertNull(adapter.queueProbe(layout.revision(), 1, WIDTH, HEIGHT, new Size(65536, 1), false, 1));
        assertNull(adapter.queueProbe(layout.revision(), 1, WIDTH, HEIGHT, target, true, 1));

        adapter.response(0, 0, layout(2, SCREEN, FLAGS, 0, WIDTH, HEIGHT), WIDTH, HEIGHT, 1, 2);
        assertEquals(Admission.SINGLE_SCREEN_REQUIRED, adapter.evidence(1, WIDTH, HEIGHT).layout());
        adapter.response(0, 0, layout(1, SCREEN, FLAGS, 1, WIDTH, HEIGHT), WIDTH, HEIGHT, 1, 3);
        assertEquals(Admission.SINGLE_SCREEN_REQUIRED, adapter.evidence(1, WIDTH, HEIGHT).layout());
        var vertical = new ExtendedDesktopSizePayload(1, SCREEN, FLAGS,
                List.of(new RemoteDisplay(SCREEN, 0, 1, WIDTH, HEIGHT, true)));
        adapter.response(0, 0, vertical, WIDTH, HEIGHT, 1, 4);
        assertEquals(Admission.SINGLE_SCREEN_REQUIRED, adapter.evidence(1, WIDTH, HEIGHT).layout());
        adapter.independentGeometry(2);
        assertEquals(Admission.STALE_LAYOUT, adapter.evidence(2, WIDTH, HEIGHT).layout());
    }

    @Test public void probeRefusalAndRestoreAreSeparateEvidence() {
        verified.set(false);
        announce(1, WIDTH, HEIGHT);
        long revision = adapter.evidence(1, WIDTH, HEIGHT).revision();
        Size target = new Size(NEXT_WIDTH, NEXT_HEIGHT);
        var rejected = adapter.queueProbe(revision, 1, WIDTH, HEIGHT, target, false, 3);
        assertNotNull(rejected);
        assertNull(adapter.queueProbe(revision, 1, WIDTH, HEIGHT, target, false, 4));
        assertTrue(adapter.claim(rejected, 1, 5));
        adapter.flushed(rejected, 6);
        adapter.response(1, 1, layout(1, SCREEN, FLAGS, 0, WIDTH, HEIGHT), 0, 0, 1, 7);
        assertEquals(Phase.REJECTED, adapter.probeStatus().phase());
        assertEquals(1, adapter.evidence(1, WIDTH, HEIGHT).serverStatus());

        var change = adapter.queueProbe(revision, 1, WIDTH, HEIGHT, target, false, 8);
        assertTrue(adapter.claim(change, 1, 9));
        adapter.flushed(change, 10);
        adapter.response(1, 0, layout(1, SCREEN, FLAGS, 0, NEXT_WIDTH, NEXT_HEIGHT), NEXT_WIDTH, NEXT_HEIGHT, 2, 11);
        assertEquals(Phase.WAITING_BASELINE, adapter.probeStatus().phase());
        assertNull(adapter.restorableProbe(2));
        adapter.applied(2, NEXT_WIDTH, NEXT_HEIGHT);
        Size original = adapter.restorableProbe(2);
        assertEquals(new Size(WIDTH, HEIGHT), original);
        long nextRevision = adapter.evidence(2, NEXT_WIDTH, NEXT_HEIGHT).revision();
        assertNull(adapter.queueProbe(nextRevision, 2, NEXT_WIDTH, NEXT_HEIGHT, original, false, 12));
        var restore = adapter.queueProbe(nextRevision, 2, NEXT_WIDTH, NEXT_HEIGHT, original, true, 12);
        assertNotNull(restore);
        assertTrue(adapter.claim(restore, 2, 13));
        adapter.flushed(restore, 14);
        adapter.response(1, 0, layout(1, SCREEN, FLAGS, 0, WIDTH, HEIGHT), WIDTH, HEIGHT, 3, 15);
        adapter.applied(3, WIDTH, HEIGHT);
        assertEquals(Phase.EFFECTIVE, adapter.probeStatus().phase());
        assertNull(adapter.restorableProbe(3));
    }

    @Test public void layoutChangeAfterConsentFencesTheQueuedPacket() {
        announce(1, WIDTH, HEIGHT);
        Size target = new Size(NEXT_WIDTH, NEXT_HEIGHT);
        long revision = adapter.evidence(1, WIDTH, HEIGHT).revision();
        var stale = adapter.queueProbe(revision, 1, WIDTH, HEIGHT, target, false, 2);
        assertNotNull(stale);
        adapter.independentGeometry(2);
        assertFalse(adapter.claim(stale, 2, 3));
        announce(2, WIDTH, HEIGHT);
        revision = adapter.evidence(2, WIDTH, HEIGHT).revision();
        var superseded = adapter.queueProbe(revision, 2, WIDTH, HEIGHT, target, false, 4);
        assertNotNull(superseded);
        adapter.response(0, 0, layout(1, SCREEN, FLAGS + 1, 0, WIDTH, HEIGHT), WIDTH, HEIGHT, 2, 5);
        assertFalse(adapter.claim(superseded, 2, 6));
        assertEquals(Phase.REJECTED, adapter.probeStatus().phase());
    }

    private void announce(long generation, int width, int height) {
        adapter.response(0, 0, layout(1, SCREEN, FLAGS, 0, width, height), width, height, generation, 1);
    }

    private ResolutionController.Command requireCommand(long generation) {
        var command = adapter.queue(generation, WIDTH, HEIGHT, NEXT_WIDTH, NEXT_HEIGHT, 1);
        assertNotNull(command);
        return command;
    }

    private static ExtendedDesktopSizePayload layout(int count, int id, int flags, int x, int w, int h) {
        return new ExtendedDesktopSizePayload(count, id, flags, List.of(new RemoteDisplay(id, x, 0, w, h, true)));
    }

    private static final class Observer implements DesktopEvents {
        final List<Boolean> support = new ArrayList<>();
        int statusChanges;
        @Override public void onConnected(String desktop, int w, int h) { }
        @Override public void onFrame(int w, int h, int[] pixels) { }
        @Override public void onError(BusinessException error) { }
        @Override public void onDisconnected() { }
        @Override public void onDiagnostic(LogLevel level, String message) { }
        @Override public void onResolutionChanged() { statusChanges++; }
        @Override public void onResizeCapabilityChanged(boolean supported) { support.add(supported); }
    }
}
