package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.SessionMetrics;
import java.io.EOFException;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class ReaderFramebufferAccessTest {
    private final FramebufferState framebuffer = new FramebufferState();
    private final FramePipelineProgress pipeline = new FramePipelineProgress(1, System::nanoTime);
    private final ReaderFramebufferAccess reader = new ReaderFramebufferAccess(framebuffer,
            new SessionMetrics(System::nanoTime), pipeline);

    @Test public void wireWaitReleasesPhysicalLockAndOnlyThePreviousCommitCanEscape() throws Exception {
        framebuffer.resize(32, 32);
        framebuffer.markValid(0, 0, 32, 32);
        framebuffer.pixels()[0] = 42;

        reader.begin();
        reader.rectangle(0);
        assertEquals(Integer.valueOf(42), reader.read(() -> {
            framebuffer.lock();
            try {
                return framebuffer.snapshotFullLocked().pixels()[0];
            } finally {
                framebuffer.unlock();
            }
        }));
        reader.end(true);

        var waiting = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var result = worker.submit(() -> {
                reader.begin();
                boolean parsed = false;
                try {
                    reader.rectangle(0);
                    framebuffer.pixels()[0] = 81;
                    reader.rectangle(1);
                    int last = reader.read(() -> waitForFinish(waiting, finish));
                    framebuffer.pixels()[1] = last;
                    parsed = true;
                } finally {
                    reader.end(parsed);
                }
                return null;
            });
            assertTrue(waiting.await(2, TimeUnit.SECONDS));
            assertTrue(framebuffer.tryLock(50));
            try {
                assertTrue(framebuffer.updateInProgress());
                assertNull(framebuffer.snapshotFullLocked());
            } finally {
                framebuffer.unlock();
            }
            finish.countDown();
            result.get(2, TimeUnit.SECONDS);
            var image = framebuffer.trySnapshotFull(50);
            assertEquals(81, image.pixels()[0]);
            assertEquals(93, image.pixels()[1]);
        } finally {
            finish.countDown();
            worker.shutdownNow();
        }
    }

    @Test public void failedReadReacquiresBeforeTaintingAndRetiresThePublicationFence() throws Exception {
        framebuffer.resize(32, 32);
        framebuffer.markValid(0, 0, 32, 32);
        reader.begin();
        reader.rectangle(1);
        assertThrows(EOFException.class, () -> reader.read(() -> { throw new EOFException(); }));
        reader.end(false);
        assertTrue(framebuffer.isTainted());
        assertFalse(framebuffer.updateInProgress());
        assertNull(framebuffer.trySnapshotFull(50));
        reader.begin();
        reader.end(false); // A decoder may already have tainted the same generation.
    }

    private static int waitForFinish(CountDownLatch waiting, CountDownLatch finish) throws IOException {
        waiting.countDown();
        try {
            if (!finish.await(3, TimeUnit.SECONDS)) throw new IOException("Timed out waiting for test");
            return 93;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException(stopped);
        }
    }
}
