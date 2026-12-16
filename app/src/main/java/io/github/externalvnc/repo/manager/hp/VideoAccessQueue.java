package io.github.externalvnc.repo.manager.hp;

import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Bounded decode-order staging for complete compressed access units. Construct and use it on
 * one owner thread. No timers, payload inspection, decoder calls, or transport behavior.
 */
final class VideoAccessQueue {
    enum Offer {
        ACCEPTED, WRONG_STREAM, OLD_ORDINAL, INVALID_SIZE, WAITING_FOR_RESTART, OVER_LIMIT
    }

    record Stream(SessionIdentity session, long generation) {
        Stream {
            Objects.requireNonNull(session);
            if (session.logicalSessionId() <= 0 || session.transportEpoch() <= 0 || generation <= 0)
                throw new IllegalArgumentException("Expected a live media scope");
        }
    }

    record Backlog(int units, int bytes) { }

    /** A queue-local identity, replaced only when a verified restart starts a new chain. */
    static final class Chain { private Chain() { } }

    /** One borrowed head. Read-only views have independent cursors and may not outlive the attempt. */
    static final class Ready {
        private final Stream stream;
        private final long ordinal;
        private final Chain chain;
        private final long admittedAtNs;
        private final byte[] payload;
        private final boolean resetBeforeDecode;

        private Ready(Stream stream, long ordinal, Chain chain, long admittedAtNs,
                      byte[] payload, boolean resetBeforeDecode) {
            this.stream = stream;
            this.ordinal = ordinal;
            this.chain = chain;
            this.admittedAtNs = admittedAtNs;
            this.payload = payload;
            this.resetBeforeDecode = resetBeforeDecode;
        }

        Stream stream() { return stream; }
        long ordinal() { return ordinal; }
        Chain chain() { return chain; }
        boolean resetBeforeDecode() { return resetBeforeDecode; }
        ByteBuffer bytes() { return ByteBuffer.wrap(payload).asReadOnlyBuffer(); }
    }

    private final Thread owner = Thread.currentThread();
    private final int unitLimit;
    private final int byteLimit;
    private final long maxResidenceNs;
    private final LongSupplier clock;
    private final ArrayDeque<Ready> buffered;
    private Stream stream;
    private long lastOrdinal;
    private int bytes;
    private Chain chain;
    private Ready delivery;

    VideoAccessQueue(Stream initial, int unitLimit, int byteLimit, long maxResidenceNs, LongSupplier clock) {
        if (unitLimit <= 0 || byteLimit <= 0 || maxResidenceNs <= 0)
            throw new IllegalArgumentException("Expected positive queue limits");
        this.stream = Objects.requireNonNull(initial);
        this.unitLimit = unitLimit;
        this.byteLimit = byteLimit;
        this.maxResidenceNs = maxResidenceNs;
        this.clock = Objects.requireNonNull(clock);
        buffered = new ArrayDeque<>(Math.min(unitLimit, byteLimit));
    }

    /**
     * Ordinals start above zero and advance by one per complete unit in decoder submission
     * order, not display order. Report missing dependencies as a gap or explicit discontinuity.
     * Only the upstream validator may attest that the unit and its usable continuation can
     * start with no earlier references and with the correct decoder configuration.
     *
     * <p>ACCEPTED transfers exclusive ownership of the whole payload array without copying.
     * The caller must not retain or mutate that array; every other result leaves it with the
     * caller. Size bounds include an outstanding delivery, not input assembly or codec memory.
     */
    Offer offer(Stream source, long ordinal, boolean verifiedRestart, byte[] payload) {
        requireOwner();
        if (!stream.equals(source)) return Offer.WRONG_STREAM;
        if (ordinal <= lastOrdinal) return Offer.OLD_ORDINAL;
        long now = clock.getAsLong();
        expire(now);
        if (ordinal - lastOrdinal > 1) discardChain();
        lastOrdinal = ordinal;
        return admit(ordinal, verifiedRestart, payload, now);
    }

    private Offer admit(long ordinal, boolean verifiedRestart, byte[] payload, long now) {
        int size = payload == null ? 0 : payload.length;
        if (size == 0 || size > byteLimit) {
            discardChain();
            return Offer.INVALID_SIZE;
        }
        if (chain == null && !verifiedRestart) return Offer.WAITING_FOR_RESTART;
        if (!fits(size)) {
            discardChain();
            if (!verifiedRestart || !fits(size)) return Offer.OVER_LIMIT;
        }
        boolean restart = chain == null;
        if (restart) chain = new Chain();
        buffered.addLast(new Ready(stream, ordinal, chain, now, payload, restart));
        bytes += size;
        return Offer.ACCEPTED;
    }

    /** Borrow without dequeuing. There can be only one delivery across all consumers. */
    Ready borrowNext(Stream expected) {
        if (!matchesStream(expected) || delivery != null) return null;
        expire(clock.getAsLong());
        delivery = buffered.peekFirst();
        return delivery;
    }

    boolean deliveryInProgress() {
        requireOwner();
        return delivery != null;
    }

    boolean isCurrentHead(Ready unit) {
        requireOwner();
        // An obsolete callback must not even expire the replacement chain.
        if (unit == null || delivery != unit || buffered.peekFirst() != unit) return false;
        expire(clock.getAsLong());
        return buffered.peekFirst() == unit;
    }

    boolean acceptDelivery(Ready unit) {
        if (!isCurrentHead(unit)) return false;
        buffered.removeFirst();
        bytes -= unit.payload.length;
        return true;
    }

    void releaseDelivery(Ready unit) {
        requireOwner();
        if (unit == null || delivery != unit) throw new IllegalStateException("Mismatched media delivery");
        delivery = null;
    }

    boolean matchesStream(Stream expected) {
        requireOwner();
        return stream.equals(expected);
    }

    /** Detect a discontinuity even when the logical stream identity did not change. */
    boolean matchesChain(Ready unit) {
        requireOwner();
        return chain == unit.chain;
    }

    void rejectDelivery(Ready unit) {
        if (matchesChain(unit)) discardChain();
    }

    /** The owner supplies a fresh identity; delayed signals from replaced streams are ignored. */
    boolean replaceStream(Stream expected, Stream next) {
        requireOwner();
        if (!stream.equals(expected) || stream.equals(next)) return false;
        stream = Objects.requireNonNull(next);
        lastOrdinal = 0;
        discardChain();
        return true;
    }

    void discontinuity(Stream expected) {
        requireOwner();
        if (stream.equals(expected)) discardChain();
    }

    /** Retained data including a revoked head until its synchronous borrower returns. */
    Backlog backlog() {
        requireOwner();
        Ready detached = detachedDelivery();
        return new Backlog(buffered.size() + (detached == null ? 0 : 1),
                bytes + (detached == null ? 0 : detached.payload.length));
    }

    private boolean fits(int size) {
        Ready detached = detachedDelivery();
        int unitBudget = unitLimit - (detached == null ? 0 : 1);
        int byteBudget = byteLimit - (detached == null ? 0 : detached.payload.length);
        return buffered.size() < unitBudget && size <= byteBudget - bytes;
    }

    private Ready detachedDelivery() {
        // If still in the queue the loan is already counted.
        return buffered.peekFirst() == delivery ? null : delivery;
    }

    private void expire(long now) {
        Ready first = buffered.peekFirst();
        if (first == null) return;
        long elapsed = now - first.admittedAtNs;
        if (elapsed < 0 || elapsed >= maxResidenceNs) discardChain();
    }

    private void discardChain() {
        buffered.clear();
        bytes = 0;
        chain = null;
    }

    private void requireOwner() {
        if (owner != Thread.currentThread()) throw new IllegalStateException("Media queue is owned by another thread");
    }
}
