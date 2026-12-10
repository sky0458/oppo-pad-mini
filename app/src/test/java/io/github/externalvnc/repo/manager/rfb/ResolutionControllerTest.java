package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.common.RemoteResolution.Phase;
import io.github.externalvnc.common.RemoteResolution.Size;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class ResolutionControllerTest {
    private static final SessionIdentity OWNER = new SessionIdentity(4, 1);
    private static final Size ORIGINAL = new Size(3840, 2160), REQUESTED = new Size(1920, 1080);
    private static final int SCREEN = 3;
    private final ResolutionController state = new ResolutionController();

    @Test public void mustFlushMatchNewGeometryAndApplyBaselineBeforeShowingEffective() {
        assertEquals(Phase.IDLE, state.status().phase());
        assertNull(state.queue(OWNER, 5, ORIGINAL, ORIGINAL, SCREEN, 0, 1));
        var command = queue();
        assertNull(state.queue(OWNER, 5, ORIGINAL, REQUESTED, SCREEN, 0, 1));
        assertTrue(state.claim(command, 5, 2));
        state.response(1, 4, REQUESTED, SCREEN, 6, 3);
        assertEquals(Phase.SENDING, state.status().phase());
        state.response(1, 0, REQUESTED, SCREEN, 6, 4);
        assertEquals(Phase.WAITING_BASELINE, state.status().phase());
        assertFalse(state.applied(5, REQUESTED));
        assertFalse(state.applied(6, ORIGINAL));
        assertFalse(state.applied(6, REQUESTED)); // Reader may observe reply before writer reports flush.
        assertFalse(state.flushed(command, 5));
        assertEquals(Phase.EFFECTIVE, state.status().phase());
        assertNull(state.restorable(5));
        assertEquals(ORIGINAL, state.restorable(6));

        var restore = state.queue(OWNER, 6, REQUESTED, ORIGINAL, SCREEN, 7, 10);
        assertNotNull(restore);
        assertEquals(7, restore.flags());
        assertTrue(state.claim(restore, 6, 11));
        assertFalse(state.flushed(restore, 12));
        assertEquals(Phase.WAITING_GEOMETRY, state.status().phase());
        state.response(1, 0, ORIGINAL, SCREEN, 7, 13);
        assertTrue(state.applied(7, ORIGINAL));
        assertNull(state.restorable(7));
        state.independentGeometry(8);
        assertEquals(Phase.IDLE, state.status().phase());
        assertNull(state.status().original());
    }

    @Test public void refusalUnrelatedRepliesAndMismatchedEvidenceCannotConfirm() {
        var denied = queue();
        state.response(1, 0, REQUESTED, SCREEN, 6, 2);
        assertEquals(Phase.QUEUED, state.status().phase());
        assertTrue(state.claim(denied, 5, 2));
        assertFalse(state.flushed(denied, 3));
        state.response(1, 1, REQUESTED, SCREEN, 5, 4);
        assertEquals(Phase.REJECTED, state.status().phase());
        assertFalse(state.applied(6, REQUESTED));
        assertFalse(state.claim(denied, 5, 5));
        assertFalse(state.flushed(denied, 5));

        for (int mismatch = 0; mismatch < 3; mismatch++) {
            var state = new ResolutionController();
            var command = state.queue(OWNER, 5, ORIGINAL, REQUESTED, SCREEN, 0, 1);
            assertTrue(state.claim(command, 5, 2));
            state.response(1, 0, mismatch == 0 ? ORIGINAL : REQUESTED,
                    mismatch == 1 ? SCREEN + 1 : SCREEN, mismatch == 2 ? 5 : 6, 3);
            assertEquals(Phase.UNCONFIRMED, state.status().phase());
            assertNull(state.queue(OWNER, 6, ORIGINAL, REQUESTED, SCREEN, 0, 4));
        }
    }

    @Test public void onlyAnUnknownWireSendRequiresClosingTheTransport() {
        var command = queue();
        assertFalse(state.expire(2));
        assertFalse(state.claim(command, 5, seconds(6)));
        assertFalse(state.expire(seconds(6)));
        assertEquals(Phase.REJECTED, state.status().phase());

        var notSent = queue();
        assertFalse(state.claim(notSent, 6, 2));
        var blocked = queue();
        assertFalse(state.claim(command, 5, 2));
        assertTrue(state.claim(blocked, 5, 3));
        assertTrue(state.expire(seconds(6)));
        assertEquals(Phase.UNCONFIRMED, state.status().phase());
    }

    @Test public void expiresGeometryAndBaselineWithoutRetrying() {
        var command = queue();
        assertTrue(state.claim(command, 5, 2));
        assertFalse(state.flushed(command, 3));
        assertFalse(state.expire(seconds(11)));
        assertEquals(Phase.UNCONFIRMED, state.status().phase());

        var second = new ResolutionController();
        var resize = second.queue(OWNER, 5, ORIGINAL, REQUESTED, SCREEN, 0, 1);
        assertNotNull(resize);
        assertTrue(second.claim(resize, 5, 2));
        assertFalse(second.flushed(resize, 3));
        second.response(1, 0, REQUESTED, SCREEN, 6, 4);
        assertFalse(second.expire(seconds(59)));
        assertFalse(second.expire(seconds(61)));
        assertEquals(Phase.UNCONFIRMED, second.status().phase());
    }

    @Test public void queueRejectionIndependentGeometryAndLateFlushRetireTheirOwner() {
        var previous = queue();
        state.rejected(previous);
        var newer = queue();
        state.rejected(previous);
        assertEquals(Phase.QUEUED, state.status().phase());
        state.response(0, 0, ORIGINAL, SCREEN, 6, 2);
        assertEquals(Phase.REJECTED, state.status().phase());

        var command = queue();
        assertFalse(state.flushed(newer, 2));
        assertTrue(state.claim(command, 5, 2));
        state.response(1, 0, REQUESTED, SCREEN, 6, 3);
        assertTrue(state.flushed(command, seconds(6)));
        assertEquals(Phase.UNCONFIRMED, state.status().phase());
    }

    @Test public void independentlyReportedLayoutRetiresPendingVerificationAndRestore() {
        var command = queue();
        assertTrue(state.claim(command, 5, 2));
        assertFalse(state.flushed(command, 3));
        state.response(1, 0, REQUESTED, SCREEN, 6, 4);
        state.independentGeometry(6);
        assertEquals(Phase.WAITING_BASELINE, state.status().phase());
        state.independentGeometry(7);
        assertEquals(Phase.UNCONFIRMED, state.status().phase());
        state.invalidateLayout();
        assertNull(state.restorable(6));
        assertNull(state.status().original());
    }

    private ResolutionController.Command queue() {
        return state.queue(OWNER, 5, ORIGINAL, REQUESTED, SCREEN, 0, 1);
    }

    private static long seconds(int value) { return TimeUnit.SECONDS.toNanos(value); }
}
