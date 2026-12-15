package io.github.externalvnc.repo.manager.hp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.repo.manager.hp.MediaAdmission.Result;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.SignatureException;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;

/** In-process fixture only. No wire format, credential values, sockets or platform services. */
public class MediaAdmissionTest {
    private static final SessionIdentity OWNER = new SessionIdentity(8, 3);
    private static final int WAIT_SECONDS = 10;
    private KeyPair enrolled;
    private byte[] pin;
    private Fixture channel;

    @Before public void enrollBeforeCreatingChannel() throws GeneralSecurityException {
        enrolled = newKeyPair();
        pin = MessageDigest.getInstance("SHA-256").digest(enrolled.getPublic().getEncoded());
        channel = new Fixture(enrolled.getPublic());
    }

    @Test public void missingOrMalformedPinCannotEvenRequestThePeerKey() throws Exception {
        for (var invalid : new byte[][] {null, new byte[0], new byte[31], new byte[33]}) {
            var attempt = new Fixture(enrolled.getPublic());
            assertTerminal(new MediaAdmission(OWNER, invalid, attempt), attempt, Result.IDENTITY_REQUIRED, "close");
        }
    }

    @Test public void unboundSessionCannotRequestCredentials() throws Exception {
        for (var invalid : new SessionIdentity[] {null, new SessionIdentity(0, 3), new SessionIdentity(8, 0)}) {
            var attempt = new Fixture(enrolled.getPublic());
            assertTerminal(new MediaAdmission(invalid, pin, attempt), attempt, Result.INVALID_SESSION, "close");
        }
    }

    @Test public void changedIdentityCannotReplaceTheRegisteredKeyEvenWithItsOwnValidProof() throws Exception {
        KeyPair other = newKeyPair();
        var changed = new Fixture(other.getPublic());
        changed.sign(other.getPrivate(), OWNER);
        var gate = new MediaAdmission(OWNER, pin, changed);
        byte[] replacement = MessageDigest.getInstance("SHA-256").digest(other.getPublic().getEncoded());
        System.arraycopy(replacement, 0, pin, 0, pin.length);
        assertTerminal(gate, changed, Result.IDENTITY_MISMATCH, "key", "close");
    }

    @Test public void claimingTheRegisteredPublicKeyIsNotProof() throws Exception {
        assertTerminal(new MediaAdmission(OWNER, pin, channel), channel, Result.PEER_PROOF_REJECTED,
                "key", "verify", "close");
    }

    @Test public void aDifferentPrivateKeyCannotProveThePinnedIdentity() throws Exception {
        channel.sign(newKeyPair().getPrivate(), OWNER);
        assertTerminal(new MediaAdmission(OWNER, pin, channel), channel, Result.PEER_PROOF_REJECTED,
                "key", "verify", "close");
    }

    @Test public void proofFromThePreviousTransportIsNotReusable() throws Exception {
        channel.sign(enrolled.getPrivate(), new SessionIdentity(8, 2));
        assertTerminal(new MediaAdmission(OWNER, pin, channel), channel, Result.PEER_PROOF_REJECTED,
                "key", "verify", "close");
    }

    @Test public void proofFromAnotherChannelOfTheSameOwnerIsNotReusable() throws Exception {
        var prior = new Fixture(enrolled.getPublic());
        prior.sign(enrolled.getPrivate(), OWNER);
        channel.proof = prior.proof;
        assertTerminal(new MediaAdmission(OWNER, pin, channel), channel, Result.PEER_PROOF_REJECTED,
                "key", "verify", "close");
    }

    @Test public void loginRefusalIsTerminalEvenIfLoginReentersTheGate() throws Exception {
        channel.sign(enrolled.getPrivate(), OWNER);
        var gate = new MediaAdmission(OWNER, pin, channel);
        channel.reenterOnLogin = gate;
        assertTerminal(gate, channel, Result.AUTHENTICATION_REJECTED, "key", "verify", "mode", "dummyLogin", "close");
    }

    @Test public void lostReplyNeverResendsTheLogin() throws Exception {
        channel.sign(enrolled.getPrivate(), OWNER);
        channel.failure = new IOException("Synthetic lost reply");
        var gate = new MediaAdmission(OWNER, pin, channel);
        assertSame(channel.failure, assertThrows(IOException.class, gate::runBlocking));
        assertEquals(Result.ALREADY_USED, gate.runBlocking());
        assertEquals(List.of("key", "verify", "mode", "dummyLogin", "close"), channel.calls);
    }

    @Test public void cancellationBeforeStartingDoesNotOpenControl() throws Exception {
        var gate = new MediaAdmission(OWNER, pin, channel);
        gate.cancel();
        assertTerminal(gate, channel, Result.CANCELLED, "close");
    }

    @Test public void cancellationDuringModeSelectionStillPreventsLogin() throws Exception {
        channel.sign(enrolled.getPrivate(), OWNER);
        var gate = new MediaAdmission(OWNER, pin, channel);
        channel.cancelOnMode = gate;
        assertTerminal(gate, channel, Result.CANCELLED, "key", "verify", "mode", "close");
    }

    @Test public void cancellationFencesLateProofAndConcurrentRestart() throws Exception {
        channel.sign(enrolled.getPrivate(), OWNER);
        var proofReady = new CountDownLatch(1);
        var releaseProof = new CountDownLatch(1);
        channel.afterVerifiedProof = () -> {
            proofReady.countDown();
            await(releaseProof, "Test did not release the held proof");
        };
        var gate = new MediaAdmission(OWNER, pin, channel);
        var owner = Executors.newSingleThreadExecutor();
        try {
            var original = owner.submit(() -> {
                return gate.runBlocking();
            });
            await(proofReady, "The transport did not verify the proof");
            gate.cancel();
            assertEquals(Result.ALREADY_USED, gate.runBlocking());
            releaseProof.countDown();
            assertEquals(Result.CANCELLED, original.get(WAIT_SECONDS, TimeUnit.SECONDS));
            assertEquals(Result.ALREADY_USED, gate.runBlocking());
            assertEquals(List.of("key", "verify", "close"), channel.calls);
        } finally {
            releaseProof.countDown();
            owner.shutdownNow();
            assertTrue("Transport owner did not stop", owner.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch gate, String message) {
        try {
            assertTrue(message, gate.await(WAIT_SECONDS, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(message, interrupted);
        }
    }

    private static void assertTerminal(MediaAdmission gate, Fixture attempt, Result result,
                                       String... expectedCalls) throws Exception {
        assertEquals(result, gate.runBlocking());
        assertEquals(Result.ALREADY_USED, gate.runBlocking());
        assertEquals(Arrays.asList(expectedCalls), attempt.calls);
    }

    private static KeyPair newKeyPair() throws GeneralSecurityException {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    /** Challenge and signature are test inputs, not a proposed authentication scheme. */
    private static final class Fixture implements MediaAdmission.Channel {
        final List<String> calls = new ArrayList<>();
        final PublicKey claim;
        final byte[] challenge = new byte[32];
        byte[] proof;
        MediaAdmission reenterOnLogin, cancelOnMode;
        IOException failure;
        Runnable afterVerifiedProof;

        Fixture(PublicKey claim) {
            this.claim = claim;
            new SecureRandom().nextBytes(challenge);
        }

        void sign(PrivateKey key, SessionIdentity owner) throws GeneralSecurityException {
            var signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(key);
            includeContext(signer, owner);
            proof = signer.sign();
        }

        private void includeContext(Signature signature, SessionIdentity owner) throws SignatureException {
            signature.update(challenge);
            signature.update(ByteBuffer.allocate(16).putLong(owner.logicalSessionId()).putLong(owner.transportEpoch()).array());
        }

        @Override public PublicKey peerKey() {
            calls.add("key");
            return claim;
        }

        @Override public boolean verifyPossession(SessionIdentity owner, PublicKey key) throws GeneralSecurityException {
            calls.add("verify");
            if (proof == null) return false;
            var verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(key);
            includeContext(verifier, owner);
            boolean verified = verifier.verify(proof);
            if (verified && afterVerifiedProof != null) afterVerifiedProof.run();
            return verified;
        }

        @Override public boolean approvedLoginAvailable() {
            calls.add("mode");
            if (cancelOnMode != null) cancelOnMode.cancel();
            return true;
        }

        @Override public boolean loginOnce() throws IOException, GeneralSecurityException {
            calls.add("dummyLogin");
            if (reenterOnLogin != null) assertEquals(Result.ALREADY_USED, reenterOnLogin.runBlocking());
            if (failure != null) throw failure;
            return false;
        }

        @Override public void close() { calls.add("close"); }
    }
}
