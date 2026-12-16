package io.github.externalvnc.repo.manager.hp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Backlog;
import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Offer;
import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Stream;
import io.github.externalvnc.repo.manager.hp.VideoDecodeHandoff.Result;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** Self-generated numbered access units, not a real bitstream or codec test. */
public class VideoDecodeHandoffTest {
    private static final Stream FIRST = new Stream(new SessionIdentity(13, 8), 3);
    private static final Stream NEXT = new Stream(FIRST.session(), 4);
    private final VideoAccessQueue queue = new VideoAccessQueue(FIRST, 3, 12, 30, () -> 0);
    private final RecordingDecoder decoder = new RecordingDecoder();
    private final VideoDecodeHandoff handoff = new VideoDecodeHandoff(queue, decoder);

    @Test public void onlyTheFirstUnitResetsAndReentryCannotSubmitAheadOfIt() {
        accepted(FIRST, 1, true);
        accepted(FIRST, 2, false);
        accepted(FIRST, 3, true); // A continuous verified point does not require another reset.
        decoder.onReset = () -> {
            assertEquals(Result.BUSY, step());
            assertEquals(new Backlog(2, 2), queue.backlog());
        };
        assertEquals(Result.SUBMITTED, step());
        assertEquals(Result.SUBMITTED, step());
        assertEquals(Result.SUBMITTED, step());
        assertEquals(Result.NO_UNIT, step());
        assertEquals(List.of("reset:3", "submit:3:1", "submit:3:2", "submit:3:3"), decoder.calls);
    }

    @Test public void resynchronizationResetsInsteadOfSubmittingDroppedDependencies() {
        accepted(FIRST, 1, true);
        assertEquals(Result.SUBMITTED, step());
        accepted(FIRST, 2, false);
        accepted(FIRST, 3, false);
        accepted(FIRST, 4, false);
        assertEquals(Offer.OVER_LIMIT, offer(FIRST, 5, false));
        assertEquals(Offer.WAITING_FOR_RESTART, offer(FIRST, 6, false));
        assertEquals(Result.NO_UNIT, step());
        accepted(FIRST, 7, true);
        accepted(FIRST, 8, false);
        assertEquals(Result.SUBMITTED, step());
        assertEquals(Result.SUBMITTED, step());
        assertEquals(List.of("reset:3", "submit:3:1", "reset:3", "submit:3:7", "submit:3:8"), decoder.calls);
    }

    @Test public void rejectedResetDoesNotSubmitTheAnchorOrItsDependents() {
        accepted(FIRST, 1, true);
        accepted(FIRST, 2, false);
        decoder.allowReset = false;
        assertEquals(Result.RESET_REJECTED, step());
        assertEquals(List.of("reset:3"), decoder.calls);
        assertEquals(Result.NO_UNIT, step());
        assertEquals(Offer.WAITING_FOR_RESTART, offer(FIRST, 3, false));
        decoder.allowReset = true;
        accepted(FIRST, 4, true);
        assertEquals(Result.SUBMITTED, step());
        assertEquals(List.of("reset:3", "reset:3", "submit:3:4"), decoder.calls);
    }

    @Test public void rejectedSubmissionDoesNotKeepTheOldDecoderHistoryOrRetry() {
        accepted(FIRST, 1, true);
        assertEquals(Result.SUBMITTED, step());
        accepted(FIRST, 2, false);
        accepted(FIRST, 3, false);
        decoder.allowSubmit = false;
        assertEquals(Result.SUBMIT_REJECTED, step());
        assertEquals(Result.NO_UNIT, step());
        assertEquals(Offer.WAITING_FOR_RESTART, offer(FIRST, 4, false));
        decoder.allowSubmit = true;
        accepted(FIRST, 5, true);
        assertEquals(Result.SUBMITTED, step());
        assertEquals(List.of("reset:3", "submit:3:1", "submit:3:2", "reset:3", "submit:3:5"), decoder.calls);
    }

    @Test public void ambiguousDecoderExceptionInvalidatesBeforePropagatingTheSameCause() {
        accepted(FIRST, 1, true);
        accepted(FIRST, 2, false);
        var cause = new IllegalStateException("Synthetic submission interrupted");
        decoder.onSubmit = () -> { throw cause; };
        assertSame(cause, assertThrows(IllegalStateException.class, this::step));
        assertEquals(Result.NO_UNIT, step());
        assertEquals(Offer.WAITING_FOR_RESTART, offer(FIRST, 3, false));
        decoder.onSubmit = () -> { };
        accepted(FIRST, 4, true);
        assertEquals(Result.SUBMITTED, step());
        assertEquals(List.of("reset:3", "submit:3:1", "reset:3", "submit:3:4"), decoder.calls);
    }

    @Test public void staleCallerCannotTakeAUnitFromTheNewGeneration() {
        accepted(FIRST, 1, true);
        assertTrue(queue.replaceStream(FIRST, NEXT));
        accepted(NEXT, 1, true);
        accepted(NEXT, 2, false);
        assertEquals(Result.STALE, step());
        assertEquals(List.of(), decoder.calls);
        assertEquals(new Backlog(2, 2), queue.backlog());
        assertEquals(Result.SUBMITTED, handoff.submitNext(NEXT));
        assertEquals(Result.SUBMITTED, handoff.submitNext(NEXT));
        assertEquals(List.of("reset:4", "submit:4:1", "submit:4:2"), decoder.calls);
    }

    @Test public void generationSwitchDuringResetNeverSubmitsThePreviousUnit() {
        accepted(FIRST, 1, true);
        decoder.allowReset = false;
        decoder.onReset = () -> {
            assertTrue(queue.replaceStream(FIRST, NEXT));
            accepted(NEXT, 1, true);
            assertEquals(Result.BUSY, handoff.submitNext(NEXT));
        };
        assertEquals(Result.STALE, step());
        assertEquals(new Backlog(1, 1), queue.backlog());
        decoder.allowReset = true;
        decoder.onReset = () -> { };
        assertEquals(Result.SUBMITTED, handoff.submitNext(NEXT));
        assertEquals(List.of("reset:3", "reset:4", "submit:4:1"), decoder.calls);
    }

    @Test public void aNewReferenceChainWithinTheSameGenerationFencesTheOldReset() {
        accepted(FIRST, 1, true);
        decoder.onReset = () -> {
            queue.discontinuity(FIRST);
            accepted(FIRST, 2, true);
            accepted(FIRST, 3, false);
        };
        assertEquals(Result.STALE, step());
        assertEquals(new Backlog(2, 2), queue.backlog());
        decoder.onReset = () -> { };
        assertEquals(Result.SUBMITTED, step());
        assertEquals(Result.SUBMITTED, step());
        assertEquals(List.of("reset:3", "reset:3", "submit:3:2", "submit:3:3"), decoder.calls);
    }

    @Test public void lateInputAcceptanceCannotReportSuccessForTheReplacementStream() {
        accepted(FIRST, 1, true);
        decoder.onSubmit = () -> {
            assertTrue(queue.replaceStream(FIRST, NEXT));
            accepted(NEXT, 1, true);
        };
        assertEquals(Result.STALE, step());
        assertEquals(new Backlog(1, 1), queue.backlog());
        decoder.onSubmit = () -> { };
        assertEquals(Result.SUBMITTED, handoff.submitNext(NEXT));
        assertEquals(List.of("reset:3", "submit:3:1", "reset:4", "submit:4:1"), decoder.calls);
    }

    @Test public void missingDecoderInputCannotBeSkippedEvenIfTheQueueHadIt() {
        accepted(FIRST, 1, true);
        assertEquals(Result.SUBMITTED, step());
        accepted(FIRST, 2, false);
        assertNotNull(queue.take(FIRST)); // Simulate ownership taken without decoder submission.
        accepted(FIRST, 3, false);
        assertEquals(Result.NEEDS_RESTART, step());
        assertEquals(Offer.WAITING_FOR_RESTART, offer(FIRST, 4, false));
        accepted(FIRST, 5, true);
        assertEquals(Result.SUBMITTED, step());
        assertEquals(List.of("reset:3", "submit:3:1", "reset:3", "submit:3:5"), decoder.calls);
    }

    private Offer offer(Stream stream, long ordinal, boolean restart) {
        // Use one byte to identify the unit. Restart permission is separate trusted metadata.
        return queue.offer(stream, ordinal, restart, new byte[] {(byte) ordinal});
    }

    private void accepted(Stream stream, long ordinal, boolean restart) {
        assertEquals(Offer.ACCEPTED, offer(stream, ordinal, restart));
    }

    private Result step() { return handoff.submitNext(FIRST); }

    private static final class RecordingDecoder implements VideoDecodeHandoff.Decoder {
        final List<String> calls = new ArrayList<>();
        boolean allowReset = true, allowSubmit = true;
        Runnable onReset = () -> { };
        Runnable onSubmit = () -> { };

        @Override public boolean reset(Stream stream) {
            calls.add("reset:" + stream.generation());
            onReset.run();
            return allowReset;
        }

        @Override public boolean submit(Stream stream, long ordinal, ByteBuffer bytes) {
            assertTrue(bytes.isReadOnly());
            assertEquals(1, bytes.remaining());
            assertEquals((byte) ordinal, bytes.get());
            calls.add("submit:" + stream.generation() + ":" + ordinal);
            onSubmit.run();
            return allowSubmit;
        }
    }
}
