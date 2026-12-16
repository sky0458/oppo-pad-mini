package io.github.externalvnc.repo.manager.hp;

import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Chain;
import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Ready;
import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Stream;
import java.nio.ByteBuffer;
import java.util.Objects;

/** One synchronous attempt on the media owner, off the UI thread. No codec or output route is registered. */
final class VideoDecodeHandoff {
    enum Result {
        SUBMITTED, WOULD_BLOCK, NO_UNIT, STALE, BUSY, NEEDS_RESTART, RESET_REJECTED, SUBMIT_REJECTED
    }

    enum Input { ACCEPTED, WOULD_BLOCK, REJECTED }

    interface Decoder {
        /** Complete the reset and establish the already verified configuration before returning true. */
        boolean reset(Stream stream);

        /**
         * Use the read-only buffer only during this call. ACCEPTED is not decoded output.
         * WOULD_BLOCK promises that no input was submitted; the owner can retry the same head
         * when the decoder can accept input, without resetting or spinning on this result.
         */
        Input submit(Stream stream, long ordinal, ByteBuffer bytes);
    }

    private final VideoAccessQueue queue;
    private final Decoder decoder;
    private Chain configuredChain;
    private Chain submittedChain;
    private long submittedOrdinal;

    VideoDecodeHandoff(VideoAccessQueue queue, Decoder decoder) {
        this.queue = Objects.requireNonNull(queue);
        this.decoder = Objects.requireNonNull(decoder);
    }

    Result submitNext(Stream expected) {
        if (!queue.matchesStream(expected)) return Result.STALE;
        if (queue.deliveryInProgress()) return Result.BUSY;
        Ready unit = queue.borrowNext(expected);
        if (unit == null) return Result.NO_UNIT;
        try {
            return send(unit);
        } finally {
            queue.releaseDelivery(unit);
        }
    }

    private Result send(Ready unit) {
        boolean keepChain = false;
        try {
            Result result = prepareAndSubmit(unit);
            keepChain = result == Result.SUBMITTED || result == Result.WOULD_BLOCK;
            return result;
        } finally {
            // Also invalidate an ambiguous exception, but never discard a replacement chain.
            if (!keepChain) queue.rejectDelivery(unit);
        }
    }

    private Result prepareAndSubmit(Ready unit) {
        boolean restart = unit.resetBeforeDecode();
        if (!restart && !continuesDecoderHistory(unit)) return Result.NEEDS_RESTART;
        if (restart && configuredChain != unit.chain()) {
            boolean reset = decoder.reset(unit.stream());
            if (!queue.isCurrentHead(unit)) return Result.STALE;
            if (!reset) return Result.RESET_REJECTED;
            configuredChain = unit.chain();
        }
        return submitInput(unit);
    }

    private Result submitInput(Ready unit) {
        Input input = Objects.requireNonNull(decoder.submit(unit.stream(), unit.ordinal(), unit.bytes()));
        if (input == Input.ACCEPTED) {
            if (!queue.acceptDelivery(unit)) return Result.STALE;
            submittedChain = unit.chain();
            submittedOrdinal = unit.ordinal();
            return Result.SUBMITTED;
        }
        if (!queue.isCurrentHead(unit)) return Result.STALE;
        return input == Input.WOULD_BLOCK ? Result.WOULD_BLOCK : Result.SUBMIT_REJECTED;
    }

    private boolean continuesDecoderHistory(Ready unit) {
        return submittedChain == unit.chain()
                && unit.ordinal() - submittedOrdinal == 1;
    }
}
