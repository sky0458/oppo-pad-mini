package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession.Publication;
import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession.PublishedLease;
import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession.UpdateOutcome;
import java.util.function.LongSupplier;

/**
 * Owns the version/publication fence, independently of the wire reader's monitor.
 * Reader calls commit only after complete protocol decoding. The renderer acquires
 * immutable pixels and exactly matching evidence without waiting for socket reads.
 * Never retain this monitor while decoding, applying pixels or closing the session.
 */
final class NativeWirePublication {
    private final NativeFrameSession session;
    private final LongSupplier clock;
    private Publication latest;
    private boolean retired;

    NativeWirePublication(NativeFrameSession session, LongSupplier clock) {
        this.session = session;
        this.clock = clock;
    }

    synchronized UpdateOutcome commit(long affectedPixels, long decodedAtNs) {
        if (retired) throw new IllegalStateException("Native publication retired");
        long packed = session.commitAutoDamage();
        var outcome = new UpdateOutcome(packed >>> 1, affectedPixels, (packed & 1L) != 0);
        if (outcome.sequence() > 0) {
            latest = new Publication(outcome, decodedAtNs, clock.getAsLong());
        }
        return outcome;
    }

    synchronized PublishedLease acquire(long outputGeneration) {
        if (retired || latest == null) return null;
        var lease = session.acquire(outputGeneration);
        if (lease == null) return null;
        if (lease.sequence() != latest.outcome().sequence()) {
            lease.close();
            throw new IllegalStateException("Native publication sequence mismatch");
        }
        return new PublishedLease(latest, lease);
    }

    synchronized void invalidate() { latest = null; }

    synchronized void retire() {
        retired = true;
        latest = null;
    }
}
