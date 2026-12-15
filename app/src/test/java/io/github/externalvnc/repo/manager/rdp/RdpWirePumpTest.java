package io.github.externalvnc.repo.manager.rdp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.repo.manager.rdp.RdpKeys.Packet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class RdpWirePumpTest {
    @Test public void draggingCannotStarveTheNativeReaderAndNeverChangesInputOrder() {
        var input = new RdpInputs(() -> 1L);
        input.resetGeometry(128, 8);
        assertEquals(InputResult.ACCEPTED, input.buttons(1));
        for (int x = 1; x <= 80; x++) assertEquals(InputResult.ACCEPTED, input.move(x, 1));
        var bridge = new Bridge();
        var frames = new AtomicInteger();
        var pump = new RdpWirePump(8, input, bridge.closing::get, frames::incrementAndGet, bridge);
        pump.run();
        assertEquals(List.of(64, 81), bridge.packetsAtRead);
        assertEquals(1, bridge.wakes);
        assertEquals(1, frames.get());
        assertEquals(0x9000, bridge.packets.get(0).code());
        for (int x = 1; x <= 80; x++) assertEquals(x, bridge.packets.get(x).x());
        assertEquals(0, input.pending());
    }

    @Test public void anExpectedCloseDrainsItsReleaseBeforeEndingTheOwnerLoop() {
        var input = new RdpInputs(() -> 1L);
        assertEquals(InputResult.ACCEPTED, input.key(0xff53, true, true, false));
        assertTrue(input.release(true));
        var bridge = new Bridge();
        bridge.closing.set(true);
        new RdpWirePump(8, input, bridge.closing::get, () -> { }, bridge).run();
        assertEquals(List.of(new Packet(2, 0x14d, 1, 0), new Packet(2, 0x14d, 0, 0)), bridge.packets);
        assertTrue(bridge.packetsAtRead.isEmpty());
        assertEquals(0, bridge.wakes);
        assertFalse(input.release(true));
    }

    private static final class Bridge implements RdpWirePump.Bridge {
        final AtomicBoolean closing = new AtomicBoolean();
        final List<Integer> packetsAtRead = new ArrayList<>();
        final List<Packet> packets = new ArrayList<>();
        int wakes;

        @Override public boolean send(long handle, Packet packet) {
            assertEquals(8, handle);
            packets.add(packet);
            return true;
        }

        @Override public void wake(long handle) {
            assertEquals(8, handle);
            wakes++;
        }

        @Override public int await(long handle) {
            assertEquals(8, handle);
            packetsAtRead.add(packets.size());
            if (packetsAtRead.size() == 1) return 1;
            closing.set(true);
            return -1;
        }
    }
}
