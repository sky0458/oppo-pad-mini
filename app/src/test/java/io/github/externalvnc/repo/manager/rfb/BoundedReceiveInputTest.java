package io.github.externalvnc.repo.manager.rfb;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.*;

public class BoundedReceiveInputTest {
    @Test(timeout = 5000) public void preservesHandshakeAndOrderedBytesAcrossRingWrap() throws Exception {
        byte[] bytes = new byte[BoundedReceiveInput.CAPACITY * 5 + 13];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i * 31);
        try (var input = new BoundedReceiveInput(new ByteArrayInputStream(bytes))) {
            assertEquals(bytes[0] & 255, input.read());
            input.start();
            byte[] actual = input.readAllBytes();
            assertArrayEquals(Arrays.copyOfRange(bytes, 1, bytes.length), actual);
            assertEquals(-1, input.read());
            assertTrue(input.summary().contains("prefetchHighWater="));
        }
    }

    @Test(timeout = 5000) public void closeWakesFullProducerAndRejectsFurtherReads() throws Exception {
        var input = new BoundedReceiveInput(new ByteArrayInputStream(new byte[BoundedReceiveInput.CAPACITY * 3]));
        input.start();
        input.close();
        assertThrows(IOException.class, input::read);
    }
}
