package io.github.externalvnc.repo.manager.rfb.codec;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.channels.SocketChannel;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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

    @Test(timeout = 10000) public void realSocketChannelConsumesLargePayloadThenReturnsToProtocolHeaders() throws Exception {
        byte[] bytes = new byte[262144 + 2];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i * 13);
        var workers = Executors.newSingleThreadExecutor();
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var channel = SocketChannel.open()) {
            var sent = workers.submit(() -> {
                try (var peer = server.accept()) {
                    peer.getOutputStream().write(bytes);
                }
                return null;
            });
            channel.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()));
            var input = new WireInput(channel.socket().getInputStream(), channel::read);
            assertEquals(bytes[0] & 255, input.readUnsignedByte());
            input.activateDirect();
            var dest = ByteBuffer.allocateDirect(262144);
            assertTrue(input.readDirect(dest, 262144, null));
            byte[] actual = new byte[262144];
            dest.flip();
            dest.get(actual);
            assertArrayEquals(Arrays.copyOfRange(bytes, 1, 262145), actual);
            assertEquals(bytes[262145] & 255, input.readUnsignedByte());
            assertFalse(input.receiveSummary().contains("directBytes=0 "));
            sent.get(5, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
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
    @Test public void partialFailurePublishesConsumedBytesWithoutRetry() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var input = new WireInput(new ByteArrayInputStream(new byte[0]), target -> {
            if (calls.getAndIncrement() == 0) {
                target.put((byte) 42);
                return 1;
            }
            throw new IOException("fixture");
        });
        input.activateDirect();
        ByteBuffer target = ByteBuffer.allocateDirect(8);
        assertThrows(IOException.class, () -> input.readDirect(target, 5, null));
        assertEquals(1, target.position());
        assertEquals(8, target.limit());
        assertEquals(2, calls.get());
        assertTrue(input.receiveSummary().contains("directBytes=1 bufferedBytes=0 directReads=1"));
    }
}
