package io.github.externalvnc.repo.manager.media;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CodecAccessUnitTest {
    @Test public void copiesDirectlyToSlicedCodecViewWithExactStartCodes() {
        byte[] wire = {99, 0, 0, 0, 3, 0x65, 1, 2, 0, 0, 0, 2, 0x41, 4, 99};
        var source = ByteBuffer.wrap(wire, 1, wire.length - 2).asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer target = ByteBuffer.allocateDirect(18).order(ByteOrder.LITTLE_ENDIAN);
        target.position(4);
        target.limit(4 + source.remaining());
        assertTrue(CodecAccessUnit.write(source, target));

        assertEquals(1, source.position());
        assertEquals(wire.length - 1, source.limit());
        assertEquals(ByteOrder.LITTLE_ENDIAN, target.order());
        int end = target.position();
        byte[] output = new byte[end - 4];
        target.position(4);
        target.get(output);
        assertArrayEquals(new byte[] {0, 0, 0, 1, 0x65, 1, 2, 0, 0, 0, 1, 0x41, 4}, output);
    }

    @Test public void failedLengthOrTruncationKeepsPositionAndNeverMakesAValidAu() {
        ByteBuffer target = ByteBuffer.allocateDirect(14);
        target.position(1);
        // First NAL is complete; second is truncated.
        var truncated = ByteBuffer.wrap(new byte[] {0, 0, 0, 1, 0x41, 0, 0, 0, 9, 1});
        assertFalse(CodecAccessUnit.write(truncated, target));
        assertEquals(1, target.position());
        assertEquals(0, truncated.position());

        assertFalse(CodecAccessUnit.write(ByteBuffer.wrap(new byte[] {0, 0, 0, 0, 1}), target));
        assertFalse(CodecAccessUnit.write(ByteBuffer.wrap(new byte[] {(byte) 0x80, 0, 0, 0, 1}), target));
        assertFalse(CodecAccessUnit.write(ByteBuffer.wrap(new byte[] {0, 0, 0, 1, 1, 0, 0}), target));
        assertEquals(1, target.position());
    }

    @Test public void rejectsExcessiveUnitCountAndSmallOrReadOnlyDestinations() {
        ByteBuffer many = ByteBuffer.allocate(4097 * 5);
        while (many.remaining() >= 5) many.putInt(1).put((byte) 0x41);
        many.flip();
        ByteBuffer target = ByteBuffer.allocateDirect(many.remaining());
        assertFalse(CodecAccessUnit.write(many, target));
        assertEquals(0, target.position());

        var valid = ByteBuffer.wrap(new byte[] {0, 0, 0, 1, 0x41});
        assertFalse(CodecAccessUnit.write(valid, ByteBuffer.allocate(4)));
        assertFalse(CodecAccessUnit.write(valid, ByteBuffer.allocate(5).asReadOnlyBuffer()));
        assertEquals(0, valid.position());
    }
}
