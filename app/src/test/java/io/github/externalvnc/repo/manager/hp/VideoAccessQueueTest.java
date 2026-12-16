package io.github.externalvnc.repo.manager.hp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Backlog;
import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Offer;
import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Stream;
import java.nio.ReadOnlyBufferException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/** Opaque synthetic bytes and controlled time; no codec, sockets or Android services. */
public class VideoAccessQueueTest {
    private static final Stream INITIAL = new Stream(new SessionIdentity(13, 8), 3);
    private final AtomicLong now = new AtomicLong();
    private final VideoAccessQueue queue = new VideoAccessQueue(INITIAL, 3, 12, 30, now::get);

    @Test public void firstDeliveryNeedsAnIndependentlyVerifiedStartAndPreservesOrder() {
        assertEquals(Offer.WAITING_FOR_RESTART, put(1, false, 3));
        assertNull(take(queue, INITIAL));
        assertEquals(Offer.ACCEPTED, put(2, true, 4));
        assertEquals(Offer.ACCEPTED, put(3, false, 5));
        assertEquals(Offer.ACCEPTED, put(4, false, 2));
        assertEquals(new Backlog(3, 11), queue.backlog());

        var first = next(2, true);
        assertEquals(INITIAL, first.stream());
        var view = first.bytes();
        assertEquals(4, view.remaining());
        assertEquals(2, view.get());
        assertEquals(0, first.bytes().position());
        assertThrows(ReadOnlyBufferException.class, () -> view.put(0, (byte) 0));
        assertEquals(new Backlog(2, 7), queue.backlog());
        next(3, false);
        next(4, false);
        assertEmpty();
    }

    @Test public void countOverflowDiscardsDependenciesWhileBytesAreBelowLimit() {
        assertEquals(Offer.ACCEPTED, put(1, true, 1));
        assertEquals(Offer.ACCEPTED, put(2, false, 1));
        assertEquals(Offer.ACCEPTED, put(3, false, 1));
        assertEquals(new Backlog(3, 3), queue.backlog());
        assertEquals(Offer.OVER_LIMIT, put(4, false, 1));
        assertEmpty();
        assertEquals(Offer.WAITING_FOR_RESTART, put(5, false, 1));
        assertEquals(Offer.ACCEPTED, put(6, true, 1));
        next(6, true);
    }

    @Test public void byteOverflowIsIndependentAndTheExactByteLimitFits() {
        assertEquals(Offer.ACCEPTED, put(1, true, 7));
        assertEquals(Offer.ACCEPTED, put(2, false, 5));
        assertEquals(new Backlog(2, 12), queue.backlog());
        assertEquals(Offer.OVER_LIMIT, put(3, false, 1));
        assertEmpty();
        assertEquals(Offer.ACCEPTED, put(4, true, 12));
        assertEquals(new Backlog(1, 12), queue.backlog());
        assertEquals(12, next(4, true).bytes().remaining());
        assertEmpty();
    }

    @Test public void independentlyVerifiedStartCanReplaceAnOverflowingChainImmediately() {
        assertEquals(Offer.ACCEPTED, put(1, true, 8));
        assertEquals(Offer.ACCEPTED, put(2, false, 4));
        assertEquals(Offer.ACCEPTED, put(3, true, 6));
        assertEquals(Offer.ACCEPTED, put(4, false, 3));
        assertEquals(new Backlog(2, 9), queue.backlog());
        next(3, true);
        next(4, false);
        assertEmpty();
    }

    @Test public void oversizedOrEmptyUnitsCannotSeedOrKeepAChain() {
        assertEquals(Offer.ACCEPTED, put(1, true, 1));
        assertEquals(Offer.INVALID_SIZE, put(2, true, 13));
        assertEmpty();
        assertEquals(Offer.WAITING_FOR_RESTART, put(3, false, 1));
        assertEquals(Offer.INVALID_SIZE, put(4, true, 0));
        assertEquals(Offer.INVALID_SIZE, queue.offer(INITIAL, 5, true, null));
        assertEmpty();
    }

    @Test public void aGapStopsDeliveryAndNoLateUnitCanRewindTheStream() {
        assertEquals(Offer.ACCEPTED, put(1, true, 1));
        assertEquals(Offer.ACCEPTED, put(2, false, 1));
        assertEquals(Offer.OLD_ORDINAL, put(2, true, 1));
        assertEquals(new Backlog(2, 2), queue.backlog());
        assertEquals(Offer.WAITING_FOR_RESTART, put(4, false, 1));
        assertEquals(Offer.OLD_ORDINAL, put(3, true, 1));
        assertEquals(Offer.OLD_ORDINAL, put(4, true, 1));
        assertEmpty();
        assertEquals(Offer.ACCEPTED, put(6, true, 1));
        next(6, true);
    }

    @Test public void exactResidenceLimitDropsTheOldAnchorAndNewerDependents() {
        assertEquals(Offer.ACCEPTED, put(1, true, 2));
        now.set(29);
        assertEquals(Offer.ACCEPTED, put(2, false, 2));
        assertEquals(new Backlog(2, 4), queue.backlog());
        now.set(30);
        assertEmpty();
        assertEquals(Offer.WAITING_FOR_RESTART, put(3, false, 2));

        assertEquals(Offer.ACCEPTED, put(4, true, 2));
        now.set(60);
        assertEquals(Offer.WAITING_FOR_RESTART, put(5, false, 2));
        assertEquals(Offer.ACCEPTED, put(6, true, 2));
        now.set(89);
        next(6, true);
        assertEmpty();
    }

    @Test public void discontinuityAndReplacementCannotBeUndoneByOldStreamWork() {
        var nextGeneration = new Stream(INITIAL.session(), 4);
        var nextTransport = new Stream(new SessionIdentity(13, 9), 1);
        assertEquals(Offer.ACCEPTED, put(1, true, 2));
        assertEquals(Offer.ACCEPTED, put(2, false, 2));
        queue.discontinuity(INITIAL);
        assertEquals(Offer.WAITING_FOR_RESTART, put(3, false, 2));
        assertEquals(Offer.ACCEPTED, put(4, true, 2));
        assertTrue(queue.replaceStream(INITIAL, nextGeneration));
        assertEquals(Offer.WRONG_STREAM, put(5, true, 2));
        assertEquals(Offer.WAITING_FOR_RESTART, queue.offer(nextGeneration, 1, false, new byte[2]));
        assertEquals(Offer.ACCEPTED, queue.offer(nextGeneration, 2, true, new byte[2]));
        assertFalse(queue.replaceStream(INITIAL, nextTransport));
        assertFalse(queue.replaceStream(nextGeneration, nextGeneration));
        queue.discontinuity(INITIAL);
        assertNull(take(queue, INITIAL));
        assertEquals(nextGeneration, next(nextGeneration, 2, true).stream());
        assertEquals(Offer.ACCEPTED, queue.offer(nextGeneration, 3, false, new byte[2]));
        assertTrue(queue.replaceStream(nextGeneration, nextTransport));
        assertEmpty(nextTransport);
        assertEquals(Offer.WRONG_STREAM, queue.offer(nextGeneration, 4, true, new byte[2]));
        assertEquals(Offer.ACCEPTED, queue.offer(nextTransport, 1, true, new byte[2]));
        assertEquals(nextTransport, next(nextTransport, 1, true).stream());
    }

    @Test public void revokedLoanRetainsItsBytesAndDoesNotInvalidateReplacement() {
        assertEquals(Offer.ACCEPTED, put(1, true, 8));
        var retired = queue.borrowNext(INITIAL);
        assertNotNull(retired);
        assertNull(queue.borrowNext(INITIAL));
        var replacement = new Stream(INITIAL.session(), 4);
        assertTrue(queue.replaceStream(INITIAL, replacement));
        assertEquals(new Backlog(1, 8), queue.backlog());

        assertEquals(Offer.OVER_LIMIT, queue.offer(replacement, 1, true, new byte[5]));
        assertEquals(Offer.ACCEPTED, queue.offer(replacement, 2, true, new byte[4]));
        assertEquals(new Backlog(2, 12), queue.backlog());
        assertFalse(queue.acceptDelivery(retired));
        queue.rejectDelivery(retired);
        queue.releaseDelivery(retired);

        assertEquals(new Backlog(1, 4), queue.backlog());
        next(replacement, 2, true);
        assertEmpty(replacement);
    }

    @Test public void aRevokedLoanStillOccupiesAUnitSlotUntilRelease() {
        var one = new VideoAccessQueue(INITIAL, 1, 12, 30, now::get);
        assertEquals(Offer.ACCEPTED, one.offer(INITIAL, 1, true, new byte[1]));
        var retired = one.borrowNext(INITIAL);
        assertNotNull(retired);
        one.discontinuity(INITIAL);
        assertEquals(Offer.OVER_LIMIT, one.offer(INITIAL, 2, true, new byte[1]));
        assertEquals(new Backlog(1, 1), one.backlog());
        one.releaseDelivery(retired);
        assertEquals(Offer.OLD_ORDINAL, one.offer(INITIAL, 2, true, new byte[1]));
        assertEquals(Offer.ACCEPTED, one.offer(INITIAL, 3, true, new byte[1]));
    }

    @Test public void aNonOwnerCannotDequeueOrMutateBufferedUnits() throws Exception {
        assertEquals(Offer.ACCEPTED, put(1, true, 2));
        var other = Executors.newSingleThreadExecutor();
        try {
            other.submit(() -> {
                assertThrows(IllegalStateException.class, () -> take(queue, INITIAL));
                assertThrows(IllegalStateException.class, () -> put(2, false, 2));
                assertThrows(IllegalStateException.class, () -> queue.discontinuity(INITIAL));
            }).get(10, TimeUnit.SECONDS);
            assertEquals(new Backlog(1, 2), queue.backlog());
            next(1, true);
        } finally {
            other.shutdownNow();
            assertTrue(other.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test public void rejectedDeliveryFromAnotherQueueCannotClearThisChain() {
        assertEquals(Offer.ACCEPTED, put(1, true, 2));
        var foreign = new VideoAccessQueue(INITIAL, 3, 12, 30, now::get);
        assertEquals(Offer.ACCEPTED, foreign.offer(INITIAL, 1, true, new byte[2]));
        var unit = take(foreign, INITIAL);
        assertNotNull(unit);
        assertFalse(queue.matchesChain(unit));
        queue.rejectDelivery(unit);
        next(1, true);
    }

    @Test public void invalidBudgetsAndIncompleteStreamIdentityFailEarly() {
        assertThrows(IllegalArgumentException.class, () -> new VideoAccessQueue(INITIAL, 0, 12, 30, now::get));
        assertThrows(IllegalArgumentException.class, () -> new VideoAccessQueue(INITIAL, 3, 0, 30, now::get));
        assertThrows(IllegalArgumentException.class, () -> new VideoAccessQueue(INITIAL, 3, 12, 0, now::get));
        assertThrows(IllegalArgumentException.class, () -> new Stream(INITIAL.session(), 0));
        assertThrows(IllegalArgumentException.class, () -> new Stream(new SessionIdentity(13, 0), 3));
    }

    private Offer put(long ordinal, boolean verifiedRestart, int size) {
        byte[] payload = new byte[size];
        if (size > 0) payload[0] = (byte) ordinal;
        return queue.offer(INITIAL, ordinal, verifiedRestart, payload);
    }

    private VideoAccessQueue.Ready next(long ordinal, boolean resetBeforeDecode) {
        return next(INITIAL, ordinal, resetBeforeDecode);
    }

    private VideoAccessQueue.Ready next(Stream stream, long ordinal, boolean resetBeforeDecode) {
        var ready = take(queue, stream);
        assertNotNull(ready);
        assertEquals(ordinal, ready.ordinal());
        assertEquals(resetBeforeDecode, ready.resetBeforeDecode());
        return ready;
    }

    private static VideoAccessQueue.Ready take(VideoAccessQueue queue, Stream stream) {
        var unit = queue.borrowNext(stream);
        if (unit != null) {
            assertTrue(queue.acceptDelivery(unit));
            queue.releaseDelivery(unit);
        }
        return unit;
    }

    private void assertEmpty() {
        assertEmpty(INITIAL);
    }

    private void assertEmpty(Stream stream) {
        assertNull(take(queue, stream));
        assertEquals(new Backlog(0, 0), queue.backlog());
    }
}
