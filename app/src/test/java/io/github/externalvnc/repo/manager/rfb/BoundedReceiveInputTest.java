package io.github.externalvnc.repo.manager.rfb;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (input.available() < BoundedReceiveInput.CAPACITY && System.nanoTime() < deadline)
            Thread.sleep(1);
        assertEquals(BoundedReceiveInput.CAPACITY, input.available());
        input.close();
        assertTrue(input.awaitStopped());
        assertThrows(IOException.class, input::read);
    }

    @Test(timeout = 5000) public void interruptWakesEmptyConsumerAndClearsWaitTimestamp() throws Exception {
        try (var source = new PipedInputStream(); var sink = new PipedOutputStream(source);
             var input = new BoundedReceiveInput(source)) {
            input.start();
            var result = new AtomicReference<Throwable>();
            var finished = new CountDownLatch(1);
            var reader = new Thread(() -> {
                try { input.read(); }
                catch (Throwable error) {
                    result.set(error);
                    if (!Thread.currentThread().isInterrupted()) result.set(new AssertionError("interrupt lost"));
                } finally { finished.countDown(); }
            });
            reader.setDaemon(true);
            reader.start();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (input.waitingSince() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
                assertTrue(input.waitingSince() != 0);
                reader.interrupt();
                assertTrue(finished.await(1, TimeUnit.SECONDS));
                assertTrue(result.get() instanceof InterruptedIOException);
                assertEquals(0, input.waitingSince());
                sink.write(37);
                assertEquals(37, input.read());
            } finally {
                reader.interrupt();
            }
        }
    }
    @Test(timeout = 5000) public void readyDataAndEofClearWaitAndNotificationDoesNotRestartIt() throws Exception {
        var workers = Executors.newSingleThreadExecutor();
        try (var source = new PipedInputStream(); var sink = new PipedOutputStream(source);
             var input = new BoundedReceiveInput(source)) {
            sink.write(73);
            input.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (input.available() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
            assertEquals(1, input.available());
            assertEquals(0, input.waitingSince());
            assertEquals(73, input.read());
            assertEquals(0, input.waitingSince());

            var pending = workers.submit(() -> input.read());
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (input.waitingSince() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
            long started = input.waitingSince();
            assertTrue(started != 0);
            synchronized (input) { input.notifyAll(); }
            assertEquals(started, input.waitingSince());
            assertFalse(pending.isDone());

            sink.close();
            assertEquals(-1, pending.get(1, TimeUnit.SECONDS).intValue());
            assertEquals(0, input.waitingSince());
            assertTrue(input.awaitStopped());
            assertEquals(-1, input.read());
            assertEquals(0, input.waitingSince());
        } finally {
            workers.shutdownNow();
        }
    }
}
