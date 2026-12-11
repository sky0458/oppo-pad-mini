package io.github.externalvnc.repo.manager.rfb.codec;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.*;

public class WireInputTest {
    @Test public void handshakePrefixThenDirectPayloadAndNextHeader() throws IOException {
        byte[] bytes = new byte[180000];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i * 17);
        var source = new ByteArrayInputStream(bytes);
        var input = new WireInput(source, target -> {
            int n = Math.min(1777, target.remaining());
            byte[] part = new byte[n];
            int read = source.read(part);
            if (read > 0) target.put(part, 0, read);
            return read;
        });
        assertEquals(bytes[0] & 255, input.readUnsignedByte());
        assertFalse(input.directEnabled());
        input.activateDirect();
        assertTrue(input.directEnabled());
        var dest = ByteBuffer.allocateDirect(150001);
        assertTrue(input.readDirect(dest, 150000, null));
        assertEquals(150000, dest.position());
        assertEquals(dest.capacity(), dest.limit());
        byte[] actual = new byte[150000];
        dest.flip();
        dest.get(actual);
        assertArrayEquals(Arrays.copyOfRange(bytes, 1, 150001), actual);
        assertEquals(bytes[150001] & 255, input.readUnsignedByte());
        assertTrue(input.receiveSummary().contains("bufferedBytes=65535"));
    }

    @Test public void fallbackAndFailureDoNotConsumeAnotherStream() throws IOException {
        var input = new WireInput(new ByteArrayInputStream(new byte[]{1,2}), null);
        input.activateDirect();
        assertFalse(input.readDirect(ByteBuffer.allocateDirect(4), 2, null));
        assertEquals(1, input.readUnsignedByte());
        var broken = new WireInput(new ByteArrayInputStream(new byte[0]), target -> -1);
        broken.activateDirect();
        assertThrows(EOFException.class, () -> broken.readDirect(ByteBuffer.allocateDirect(4), 1, null));
        assertThrows(IOException.class, () -> broken.readDirect(ByteBuffer.allocateDirect(4), 5, null));
    }
}
