package io.github.externalvnc.repo.manager.media;

import static io.github.externalvnc.repo.manager.media.EncodedVideoQueue.Admission.*;
import static org.junit.Assert.*;

import java.nio.ByteBuffer;
import org.junit.Test;

public class EncodedVideoQueueTest {
    @Test public void sequenceIsFifoAndOnlyStartsOnSync() {
        var queue = new EncodedVideoQueue();
        assertTrue(queue.begin(1, 60));
        assertEquals(WAITING_FOR_SYNC, queue.offer(unit(1, 1, false, 20, 0), 0));
        var first = unit(1, 2, true, 20, 0);
        var second = unit(1, 3, false, 10, 0);
        assertEquals(ACCEPTED, queue.offer(first, 10));
        assertEquals(ACCEPTED, queue.offer(second, 11));
        assertTrue(first.payload().isReadOnly());
        first.payload().position(7);
        assertEquals(30, queue.queuedBytes());
        assertSame(first, queue.poll(1, 12));
        assertEquals(10, queue.queuedBytes());
        assertSame(second, queue.poll(1, 13));
        assertEquals(0, queue.queuedBytes());
        assertNull(queue.poll(1, 14));
    }

    @Test public void countOverflowDiscardsReferenceChainAndCannotBeClearedByLaterSyncInSameGeneration() {
        var queue = new EncodedVideoQueue();
        assertTrue(queue.begin(2, 60));
        for (int i = 1; i <= EncodedVideoQueue.MAX_UNITS; i++) {
            assertEquals(ACCEPTED, queue.offer(unit(2, i, i == 1, 7, 0), 0));
        }
        assertEquals(EncodedVideoQueue.MAX_UNITS, queue.queuedUnits());
        assertEquals(RESTART_REQUIRED, queue.offer(unit(2, 9, false, 7, 0), 0));
        assertEquals(0, queue.queuedUnits());
        assertEquals(0, queue.queuedBytes());
        assertTrue(queue.restartRequired(2));
        assertNull(queue.poll(2, 1));
        assertFalse(queue.begin(2, 60));
        assertEquals(RESTART_REQUIRED, queue.offer(unit(2, 10, true, 7, 1), 1));
        assertTrue(queue.begin(3, 30));
        assertEquals(STALE, queue.offer(unit(2, 11, true, 7, 1), 1));
        queue.retire(2);
        assertEquals(ACCEPTED, queue.offer(unit(3, 1, true, 7, 1), 1));
        queue.retire(3);
        assertEquals(STALE, queue.offer(unit(3, 2, true, 7, 1), 1));
    }

    @Test public void bytesAndElapsedTimeAreIndependentAdmissionLimits() {
        var queue = new EncodedVideoQueue();
        assertTrue(queue.begin(1, 60));
        var large = unit(1, 1, true, EncodedVideoQueue.MAX_BYTES, 10);
        assertEquals(ACCEPTED, queue.offer(large, 10));
        assertEquals(RESTART_REQUIRED, queue.offer(unit(1, 2, false, 1, 100), 100));
        assertEquals(0, queue.queuedBytes());
        assertTrue(queue.begin(2, 60));
        assertEquals(ACCEPTED, queue.offer(unit(2, 1, true, 1, 10), 11));
        assertNull(queue.poll(2, 33_333_345L));
        assertTrue(queue.restartRequired(2));
        assertTrue(queue.begin(3, 30));
        assertEquals(RESTART_REQUIRED, queue.offer(unit(3, 1, true, 1, 100), 99));
    }

    @Test public void invalidBandMetadataOrDiscontinuityCannotEnterCodec() {
        var queue = new EncodedVideoQueue();
        assertTrue(queue.begin(1, 60));
        assertEquals(RESTART_REQUIRED, queue.offer(new EncodedVideoQueue.Unit(1, 1, 3, 90_000,
                1, 4, 1, true, true, false, 0, ByteBuffer.allocate(1)), 0));
        assertTrue(queue.begin(2, 60));
        assertEquals(ACCEPTED, queue.offer(new EncodedVideoQueue.Unit(2, 1, 3, 90_000,
                0, 1, 1, true, true, true, 0, ByteBuffer.allocate(1)), 0));
        assertEquals(RESTART_REQUIRED, queue.offer(new EncodedVideoQueue.Unit(2, 2, 5, 90_000,
                0, 1, 1, true, true, true, 0, ByteBuffer.allocate(1)), 0));
    }

    private static EncodedVideoQueue.Unit unit(long generation, long frame, boolean sync, int size, long now) {
        return new EncodedVideoQueue.Unit(generation, frame, frame * 3000, 90_000, 0, 1, 1,
                true, sync, false, now, ByteBuffer.allocate(size));
    }
}
