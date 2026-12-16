package io.github.externalvnc.repo.manager.hp;

import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Chain;
import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Ready;
import io.github.externalvnc.repo.manager.hp.VideoAccessQueue.Stream;
import java.nio.ByteBuffer;
import java.util.Objects;

/** One synchronous consumer on the queue owner. No codec or output route is registered. */
final class VideoDecodeHandoff {
    enum Result {
        SUBMITTED, NO_UNIT, STALE, BUSY, NEEDS_RESTART, RESET_REJECTED, SUBMIT_REJECTED
    }

    interface Decoder {
        /** Complete the reset and establish the already verified configuration before returning true. */
        boolean reset(Stream stream);

        /** Use the read-only buffer synchronously. True is input acceptance, not decoded output. */
        boolean submit(Stream stream, long ordinal, ByteBuffer bytes);
    }

    private final VideoAccessQueue queue;
    private final Decoder decoder;
    private boolean busy;
    private Chain submittedChain;
    private long submittedOrdinal;

    VideoDecodeHandoff(VideoAccessQueue queue, Decoder decoder) {
        this.queue = Objects.requireNonNull(queue);
        this.decoder = Objects.requireNonNull(decoder);
    }

    Result submitNext(Stream expected) {
        if (!queue.matchesStream(expected)) return Result.STALE;
        if (busy) return Result.BUSY;
        busy = true;
        try {
            Ready unit = queue.take(expected);
            return unit == null ? Result.NO_UNIT : send(unit);
        } finally {
            busy = false;
        }
    }

    private Result send(Ready unit) {
        boolean accepted = false;
        try {
            if (unit.resetBeforeDecode()) {
                boolean reset = decoder.reset(unit.stream());
                if (!queue.matchesChain(unit)) return Result.STALE;
                if (!reset) return Result.RESET_REJECTED;
            } else if (!continuesDecoderHistory(unit)) {
                return Result.NEEDS_RESTART;
            }
            accepted = decoder.submit(unit.stream(), unit.ordinal(), unit.bytes());
            if (!queue.matchesChain(unit)) return Result.STALE;
            if (!accepted) return Result.SUBMIT_REJECTED;
            submittedChain = unit.chain();
            submittedOrdinal = unit.ordinal();
            return Result.SUBMITTED;
        } finally {
            // Also invalidate an ambiguous exception, but never discard a replacement chain.
            if (!accepted) queue.rejectDelivery(unit);
        }
    }

    private boolean continuesDecoderHistory(Ready unit) {
        return submittedChain == unit.chain()
                && unit.ordinal() - submittedOrdinal == 1;
    }
}
