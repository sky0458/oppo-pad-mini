package io.github.externalvnc.repo.manager.hp;

import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Local policy for one transport attempt. No protocol or production channel is registered. */
final class MediaAdmission {
    enum Result {
        INVALID_SESSION, IDENTITY_REQUIRED, IDENTITY_MISMATCH, PEER_PROOF_REJECTED,
        AUTHENTICATION_MODE_UNAVAILABLE, AUTHENTICATION_REJECTED, AUTHENTICATED, CANCELLED, ALREADY_USED
    }

    /**
     * Trusted local adapter, not a set of flags sent by a peer. All operations must stay on the
     * same protected channel; replacement, redirection or loss of session ownership is terminal.
     */
    interface Channel extends AutoCloseable {
        /** First point at which a connection may be opened. */
        PublicKey peerKey() throws IOException, GeneralSecurityException;

        /** Locally verify fresh proof for this channel, session and exact pinned key. */
        boolean verifyPossession(SessionIdentity session, PublicKey key) throws IOException, GeneralSecurityException;

        /** Consult only authenticated information. An alternate mode is not permission. */
        boolean approvedLoginAvailable();

        /** First point at which credentials may be accessed. Never retry within the adapter. */
        boolean loginOnce() throws IOException, GeneralSecurityException;

        @Override void close() throws IOException;
    }

    private final SessionIdentity session;
    private final byte[] pin;
    private final AtomicReference<Channel> pending;
    private final AtomicBoolean loginPermit = new AtomicBoolean(true);

    /** The caller supplies the target's independently registered SHA-256 public-key pin. */
    MediaAdmission(SessionIdentity session, byte[] registeredPin, Channel channel) {
        this.session = session;
        pin = registeredPin != null && registeredPin.length == 32 ? registeredPin.clone() : null;
        pending = new AtomicReference<>(Objects.requireNonNull(channel));
    }

    /** Revoke a not-yet-admitted login, including when proof completion arrives late. */
    void cancel() { loginPermit.set(false); }

    Result runBlocking() throws IOException, GeneralSecurityException {
        // Consume before any callbacks. Even re-entry or an ambiguous login failure cannot retry.
        Channel channel = pending.getAndSet(null);
        if (channel == null) return Result.ALREADY_USED;
        try (channel) {
            if (session == null || session.logicalSessionId() <= 0 || session.transportEpoch() <= 0)
                return Result.INVALID_SESSION;
            if (pin == null) return Result.IDENTITY_REQUIRED;
            if (!loginPermit.get()) return Result.CANCELLED;
            return authenticate(channel);
        }
    }

    private Result authenticate(Channel channel) throws IOException, GeneralSecurityException {
        PublicKey key = channel.peerKey();
        if (!matchesPin(key)) return Result.IDENTITY_MISMATCH;
        boolean proved = channel.verifyPossession(session, key);
        if (!loginPermit.get()) return Result.CANCELLED;
        if (!proved) return Result.PEER_PROOF_REJECTED;
        if (!channel.approvedLoginAvailable()) return Result.AUTHENTICATION_MODE_UNAVAILABLE;
        if (!loginPermit.compareAndSet(true, false)) return Result.CANCELLED;
        // Authentication alone never authorizes a media channel.
        return channel.loginOnce() ? Result.AUTHENTICATED : Result.AUTHENTICATION_REJECTED;
    }

    private boolean matchesPin(PublicKey key) throws GeneralSecurityException {
        if (key == null || !"X.509".equals(key.getFormat())) return false;
        byte[] encoded = key.getEncoded();
        return encoded != null && encoded.length != 0
                && MessageDigest.isEqual(pin, MessageDigest.getInstance("SHA-256").digest(encoded));
    }
}
