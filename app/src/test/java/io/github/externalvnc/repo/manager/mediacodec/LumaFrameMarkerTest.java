package io.github.externalvnc.repo.manager.mediacodec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import io.github.externalvnc.repo.VideoProofDevice.Failure;
import io.github.externalvnc.repo.VideoProofDevice.Fault;
import java.nio.ByteBuffer;
import org.junit.Test;

public class LumaFrameMarkerTest {
    @Test public void readsThePaddedCropAndPixelStrideWithoutMovingTheBorrowedCursor() throws Exception {
        int offset = 3, row = 160, pixel = 2, left = 4, top = 5;
        for (int expected = 1; expected <= 8; expected++) {
            var plane = ByteBuffer.allocate(row * 70 + offset);
            plane.position(offset);
            for (int bit = 0; bit < 4; bit++) {
                int x = left + 16 + (bit & 1) * 32;
                int y = top + 16 + (bit >> 1) * 32;
                plane.put(offset + y * row + x * pixel, (byte) ((expected & (1 << bit)) == 0 ? 32 : 220));
            }
            assertEquals(expected, LumaFrameMarker.read(plane, row, pixel, left, top));
            assertEquals(offset, plane.position());
        }
    }

    @Test public void rejectsTruncationAndAmbiguousLumaInsteadOfGuessing() {
        var shortPlane = ByteBuffer.allocate(64);
        assertEquals(Fault.OUTPUT,
                assertThrows(Failure.class, () -> LumaFrameMarker.read(shortPlane, 64, 1, 0, 0)).fault());
        var plane = ByteBuffer.allocate(4096);
        plane.put(16 * 64 + 16, (byte) 125);
        assertEquals(Fault.CONTENT,
                assertThrows(Failure.class, () -> LumaFrameMarker.read(plane, 64, 1, 0, 0)).fault());
    }
}
