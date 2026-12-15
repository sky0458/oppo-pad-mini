package io.github.externalvnc.repo.manager.media;

import static io.github.externalvnc.repo.manager.media.VideoBandLedger.Admission.ACCEPTED;
import static io.github.externalvnc.repo.manager.media.VideoBandLedger.Admission.FULL;
import static io.github.externalvnc.repo.manager.media.VideoBandLedger.Admission.INVALID;
import static io.github.externalvnc.repo.manager.media.VideoBandLedger.Admission.STALE;
import static org.junit.Assert.*;

import java.util.List;
import org.junit.Test;

public class VideoBandLedgerTest {
    @Test public void mergesOnlyFifoCompleteFramesWithLatestTicketPerBand() {
        var ledger = new VideoBandLedger();
        assertTrue(ledger.reset(1, 4));
        long first = accept(ledger, 7, 0, 1, false);
        long second = accept(ledger, 7, 1, 3, false);
        long latest = accept(ledger, 7, 0, 3, false);
        long third = accept(ledger, 7, 2, 7, false);
        long fourth = accept(ledger, 7, 3, 15, true);
        long delta = accept(ledger, 8, 2, 4, true);
        complete(ledger, latest, second, third, fourth, delta);
        assertNull(ledger.pollReady(1));
        assertTrue(ledger.retains(1, first));
        complete(ledger, first);
        assertFalse(ledger.retains(1, first));
        var baseline = ledger.pollReady(1);
        assertEquals(7, baseline.frameId());
        assertEquals(List.of(latest, second, third, fourth), baseline.bandTickets());
        assertTrue(ledger.retains(1, third));
        assertEquals(List.of(latest, second, delta, fourth), ledger.pollReady(1).bandTickets());
        assertFalse(ledger.retains(1, third));
        assertTrue(ledger.retains(1, second));
        assertNull(ledger.pollReady(1));
    }

    @Test public void doesNotAccumulatePartialInitialFramesIntoABaseline() {
        var ledger = new VideoBandLedger();
        ledger.reset(1, 4);
        long partial = accept(ledger, 1, 0, 1, true);
        complete(ledger, partial);
        assertNull(ledger.pollReady(1));
        assertFalse(ledger.retains(1, partial));
        long second = accept(ledger, 2, 1, 2, false);
        complete(ledger, second);
        assertNull(ledger.pollReady(1));
        long third = accept(ledger, 2, 2, 6, false);
        long fourth = accept(ledger, 2, 3, 14, true);
        complete(ledger, third, fourth);
        assertNull(ledger.pollReady(1));
    }

    @Test public void rejectsGapsWrongCumulativeMasksAndBadEpochsWithoutChangingState() {
        var ledger = new VideoBandLedger();
        assertEquals(STALE, ledger.submit(0, 1, 0, 1, true).admission());
        ledger.reset(1, 4);
        assertEquals(INVALID, ledger.submit(1, 0, 0, 1, true).admission());
        assertEquals(INVALID, ledger.submit(1, 5, 4, 16, true).admission());
        assertEquals(INVALID, ledger.submit(1, 5, 0, 15, false).admission());
        long first = accept(ledger, 5, 0, 1, false);
        assertEquals(INVALID, ledger.submit(1, 6, 1, 2, true).admission());
        assertEquals(INVALID, ledger.submit(1, 5, 1, 2, true).admission());
        long second = accept(ledger, 5, 1, 3, true);
        assertEquals(INVALID, ledger.submit(1, 5, 1, 3, true).admission());
        assertEquals(INVALID, ledger.submit(1, 7, 1, 2, true).admission());
        assertEquals(STALE, ledger.submit(2, 6, 1, 2, true).admission());
        complete(ledger, first, second);
        assertFalse(ledger.complete(1, first));
        assertTrue(ledger.reset(2, 1));
        assertFalse(ledger.reset(2, 4));
        var reused = ledger.submit(2, Long.MAX_VALUE, 0, 1, true);
        assertEquals(first, reused.ticketId());
        assertFalse(ledger.complete(1, first));
        assertNull(ledger.pollReady(1));
        assertFalse(ledger.retains(1, first));
        assertTrue(ledger.complete(2, reused.ticketId()));
        assertEquals(2, ledger.pollReady(2).epoch());
        assertEquals(INVALID, ledger.submit(2, 1, 0, 1, true).admission());
    }

    @Test public void permitsRetryAfterOutstandingAndFrameCapacityBecameAvailable() {
        var ledger = new VideoBandLedger();
        ledger.reset(1, 1);
        long oldest = accept(ledger, 1, 0, 1, false);
        for (int i = 1; i < VideoBandLedger.MAX_OUTSTANDING_TICKETS; i++) {
            accept(ledger, 1, 0, 1, false);
        }
        assertEquals(FULL, ledger.submit(1, 1, 0, 1, true).admission());
        complete(ledger, oldest);
        long latest = accept(ledger, 1, 0, 1, true);
        for (long id = oldest + 1; id <= latest; id++) complete(ledger, id);
        long second = accept(ledger, 2, 0, 1, true);
        complete(ledger, second);
        assertEquals(FULL, ledger.submit(1, 3, 0, 1, true).admission());
        assertEquals(List.of(latest), ledger.pollReady(1).bandTickets());
        accept(ledger, 3, 0, 1, true);
        assertEquals(List.of(second), ledger.pollReady(1).bandTickets());
        assertNull(ledger.pollReady(1));
    }

    private static long accept(VideoBandLedger ledger, long frame, int band, int mask, boolean end) {
        var result = ledger.submit(1, frame, band, mask, end);
        assertEquals(ACCEPTED, result.admission());
        return result.ticketId();
    }

    private static void complete(VideoBandLedger ledger, long... tickets) {
        for (long ticket : tickets) assertTrue(ledger.complete(1, ticket));
    }
}
