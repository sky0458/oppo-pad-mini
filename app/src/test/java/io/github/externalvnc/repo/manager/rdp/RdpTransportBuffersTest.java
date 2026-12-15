package io.github.externalvnc.repo.manager.rdp;

import static org.junit.Assert.*;

import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class RdpTransportBuffersTest {
    @Test public void applicationLeaseNeverAliasesNextOrWrongEpochAndRejectsUnprovedAck() {
        var frames = new RdpFrames();
        var id = new SessionIdentity(20, 7);
        assertNotNull(frames.publish(id, 1, 16, 16, 1, 1, (b, w, h) -> 1));
        assertNull(frames.acquire(new SessionIdentity(20, 8), 1, 1, true));
        var hold = frames.acquire(id, 1, 1, false);
        assertNotNull(hold);
        assertNotNull(frames.publish(id, 2, 32, 32, 2, 2, (b, w, h) -> 2));
        assertNull(frames.acquire(id, 2, 2, true));
        assertEquals(1, hold.metadata().frameSequence());
        assertEquals(16, hold.width());
        assertFalse(hold.finishAcknowledged(true));
        assertFalse(hold.finishAcknowledged(true));
        var latest = frames.acquire(id, 2, 2, true);
        assertNotNull(latest);
        assertEquals(2, latest.metadata().frameSequence());
        frames.close();
        assertNull(frames.acquire(id, 2, 2, true));
        latest.close();
    }

    @Test public void pressureCancelsOnlyHoverAndNeverSilentlyPartiallyAcceptsWheel() {
        var clock = new AtomicLong(1);
        var input = new RdpInputs(clock::get);
        input.resetGeometry(1920, 1080);
        assertEquals(InputResult.ACCEPTED, input.move(1, 1));
        assertEquals(InputResult.COALESCED, input.move(2, 2));
        assertEquals(InputResult.ACCEPTED, input.buttons(1));
        assertEquals(InputResult.ACCEPTED, input.move(3, 3));
        assertEquals(InputResult.ACCEPTED, input.move(4, 4));
        assertEquals(InputResult.ACCEPTED, input.buttons(0));
        assertEquals(2, input.poll().packets().get(0).x());
        assertEquals(0x9000, input.poll().packets().get(0).code());
        assertEquals(3, input.poll().packets().get(0).x());
        assertEquals(4, input.poll().packets().get(0).x());
        assertEquals(0x1000, input.poll().packets().get(0).code());
        assertNull(input.poll());
        assertEquals(InputResult.REJECTED, input.wheel(true, 129, false, false));
        assertEquals(InputResult.ACCEPTED, input.wheel(false, 3, true, false));
        clock.addAndGet(81_000_000);
        assertNull(input.poll());
    }

    @Test public void vncFactoryRemainsIndependentAndRdpIsFailClosedWhenNotPackaged() {
        var vncCalls = new AtomicLong();
        var routes = new DesktopConnections((profile, u, pw, m, events) -> {
            vncCalls.incrementAndGet();
            return null;
        }, false, () -> { throw new AssertionError("VNC and disabled RDP must not initialize RDP storage"); });
        var mode = io.github.externalvnc.common.ConnectionMode.DIRECT;
        var auth = io.github.externalvnc.common.AuthMode.AUTO;
        var vnc = new io.github.externalvnc.common.ConnectionProfile("profile-a", "Mac", "localhost", 5900,
                "", auth, mode, 1, 0);
        routes.create(vnc, "", "", auth, null);
        var rdp = new io.github.externalvnc.common.ConnectionProfile("profile-b", "Windows", "localhost", 3389,
                "test", auth, mode, 1, 0, io.github.externalvnc.common.RemoteProtocol.RDP, "");
        var failure = assertThrows(io.github.externalvnc.common.BusinessException.class,
                () -> routes.create(rdp, "", "", auth, null));
        assertEquals(io.github.externalvnc.common.BusinessException.Code.RDP_UNAVAILABLE, failure.code());
        assertEquals(1, vncCalls.get());
    }

    @Test public void aliasesHoldTheirSharedWindowsKeyUntilTheLastRelease() {
        var input = new RdpInputs(() -> 1L);
        assertEquals(InputResult.ACCEPTED, input.key(0xffe7, true, true, false));
        assertEquals(InputResult.COALESCED, input.key(0xffeb, true, true, false));
        assertEquals(InputResult.IGNORED, input.key(0xffeb, true, true, true));
        assertEquals(InputResult.COALESCED, input.key(0xffe7, false, true, false));
        assertEquals(InputResult.ACCEPTED, input.key(0xffeb, false, true, false));
        assertEquals(new RdpKeys.Packet(2, 0x15b, 1, 0), input.poll().packets().get(0));
        assertEquals(new RdpKeys.Packet(2, 0x15b, 0, 0), input.poll().packets().get(0));
        assertNull(input.poll());
    }

    @Test public void cleanupKeepsEdgesAndDoesNotStartAStalePhysicalRepeat() {
        var input = new RdpInputs(() -> 1L);
        input.resetGeometry(100, 100);
        int right = 0xff53;
        assertEquals(InputResult.IGNORED, input.key(right, true, true, true));
        assertEquals(InputResult.ACCEPTED, input.key(right, true, true, false));
        assertEquals(InputResult.COALESCED, input.key(right, true, true, false));
        assertEquals(InputResult.ACCEPTED, input.key(right, true, true, true));
        assertEquals(InputResult.ACCEPTED, input.buttons(4));
        assertEquals(InputResult.ACCEPTED, input.move(12, 34));
        assertTrue(input.release(true));
        var first = input.poll().packets().get(0);
        assertEquals(0x14d, first.code());
        assertEquals(1, first.x());
        assertEquals(1, input.poll().packets().get(0).y());
        assertEquals(0xa000, input.poll().packets().get(0).code());
        var finalBatch = input.poll();
        assertTrue(finalBatch.close());
        assertFalse(finalBatch.motion());
        assertEquals(0x2000, finalBatch.packets().get(0).code());
        assertEquals(0, finalBatch.packets().get(1).x());
        assertNull(input.poll());
        assertEquals(InputResult.CLOSED, input.key('a', true, true, false));
    }
}
