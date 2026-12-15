package io.github.externalvnc.repo.manager.rdp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class RdpOutputTest {
    @Test public void onlyTheTrustedCurrentGenerationAdmitsInputAndReplay() {
        var id = new SessionIdentity(10, 3);
        var events = new Events();
        var nativeSource = new Source();
        var output = new RdpOutput(new Object(), events, id, new FramePipelineProgress(3, () -> 10),
                (width, height) -> events.events.add("input:" + width + "x" + height),
                () -> events.events.add("baseline"), nativeSource);
        output.publish(5);
        assertFalse(output.ready());
        assertFalse(output.replay());
        assertTrue(events.events.isEmpty());

        nativeSource.sequence = 1;
        output.publish(5); // Snapshot rejected; a decoded sequence alone is not a trusted buffer.
        assertFalse(output.ready());
        assertNull(output.capture(id, 2, 1, true));
        assertEquals(List.of("input:16x8", "generation:2"), events.events);

        nativeSource.copied = 1;
        output.publish(5);
        assertTrue(output.ready());
        assertEquals(List.of("input:16x8", "generation:2", "baseline", "available:2:true"), events.events);
        assertNull(output.capture(new SessionIdentity(10, 4), 2, 1, true));
        try (var lease = output.capture(id, 2, 1, true)) { assertNotNull(lease); }
        output.publish(5); // Duplicate does not revoke an already established baseline.
        assertTrue(output.ready());

        nativeSource.width = 32;
        nativeSource.sequence = 2;
        output.publish(5); // Old geometry cannot lend its valid buffer to a different generation.
        assertFalse(output.ready());
        assertFalse(output.replay());
        assertNull(output.capture(id, 3, 2, true));
        nativeSource.copied = 2;
        output.publish(5);
        assertTrue(output.ready());
        assertTrue(output.replay());
        output.close();
        assertFalse(output.ready());
        assertNull(output.capture(id, 3, 2, true));
    }

    private static final class Source implements RdpOutput.Source {
        int width = 16;
        long sequence, copied;

        @Override public long describe(long handle, int[] dimensions) {
            assertEquals(5, handle);
            dimensions[0] = width;
            dimensions[1] = 8;
            return sequence;
        }

        @Override public long snapshot(long handle, ByteBuffer pixels, int width, int height) {
            assertEquals(5, handle);
            assertEquals(this.width, width);
            assertEquals(8, height);
            pixels.putInt(0, 0xff123456);
            return copied;
        }
    }

    private static final class Events implements DesktopEvents {
        final List<String> events = new ArrayList<>();

        @Override public void onFrameGeneration(long generation) { events.add("generation:" + generation); }
        @Override public void onFrameAvailable(long generation, boolean priority) {
            events.add("available:" + generation + ":" + priority);
        }
        @Override public void onConnected(String desktopName, int width, int height) { }
        @Override public void onFrame(int width, int height, int[] pixels) { }
        @Override public void onError(BusinessException error) { }
        @Override public void onDisconnected() { }
        @Override public void onDiagnostic(LogLevel level, String message) { }
    }
}
