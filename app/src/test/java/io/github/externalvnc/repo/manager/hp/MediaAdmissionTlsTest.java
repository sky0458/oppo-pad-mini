package io.github.externalvnc.repo.manager.hp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.repo.RemoteConnection;
import io.github.externalvnc.repo.manager.hp.MediaAdmission.Result;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** QA-T01: real TLS on ephemeral CI loopback; all application markers are test-only. */
public class MediaAdmissionTlsTest {
    @ClassRule public static final TemporaryFolder KEYS = TemporaryFolder.builder().assureDeletion().build();
    private static LoopbackCertificates ca;
    private static final SessionIdentity OWNER = new SessionIdentity(1, 1);
    private static final int TIMEOUT_MS = 10_000;
    private static final String ALLOWED = "qa-t01-login", OTHER = "qa-t01-other";
    private static final byte LOGIN = 'L', ACCEPT = 'Y', REJECT = 'N';

    @BeforeClass public static void createIssuer() throws Exception {
        ca = new LoopbackCertificates(KEYS.getRoot().toPath());
    }

    @Test public void matchedIdentity() throws Exception {
        var registered = ca.issue();
        exercise(registered, registered.pin(), true, ACCEPT, false, Result.AUTHENTICATED, 1);
    }

    @Test public void absentPin() throws Exception {
        exercise(ca.issue(), null, true, ACCEPT, false, Result.IDENTITY_REQUIRED, 0);
    }

    @Test public void changedIdentityStillPassesNormalTlsAndFailsOnlyTheIndependentPin() throws Exception {
        var registered = ca.issue();
        var changed = ca.issue();
        exercise(changed, registered.pin(), true, ACCEPT, false, Result.IDENTITY_MISMATCH, 0);
    }

    @Test public void authenticatedPeerUnsupportedLoginMode() throws Exception {
        var registered = ca.issue();
        exercise(registered, registered.pin(), false, ACCEPT, false, Result.AUTHENTICATION_MODE_UNAVAILABLE, 0);
    }

    @Test public void explicitLoginRejection() throws Exception {
        var registered = ca.issue();
        exercise(registered, registered.pin(), true, REJECT, false, Result.AUTHENTICATION_REJECTED, 1);
    }

    @Test public void cancelBeforePeerProof() throws Exception {
        var registered = ca.issue();
        exercise(registered, registered.pin(), true, ACCEPT, true, Result.CANCELLED, 0);
    }

    private static void exercise(LoopbackCertificates.Identity offered, byte[] pin, boolean allowLogin, byte reply,
                                 boolean cancel, Result expected, int logins) throws Exception {
        byte[] original = pin == null ? null : pin.clone();
        var verified = new AtomicBoolean();
        try (var peer = new Peer(offered.server(), allowLogin, reply, verified)) {
            var client = new Client(ca.client(), peer.endpoint(), verified);
            var gate = new MediaAdmission(OWNER, pin, client);
            if (cancel) client.beforeHandshake = gate::cancel;
            assertEquals(expected, startSession(gate));
            assertEquals(Result.ALREADY_USED, gate.runBlocking());
            int connections = pin == null ? 0 : 1;
            assertEquals(connections, client.attempts);
            assertEquals(connections, client.handshakes);
            assertEquals(new Observed(connections, logins, 0, 0), peer.finish());
            if (cancel) assertTrue("Late successful proof must actually arrive", verified.get());
            assertTrue("Enrollment changed", Arrays.equals(original, pin));
        }
    }

    /** Enter the normal domain lifecycle with a test-only factory, never a saved VNC or RDP profile. */
    private static Result startSession(MediaAdmission gate) {
        var once = new AtomicBoolean();
        var outcome = new AtomicReference<Result>();
        var session = new RemoteSession((profile, user, password, mode, sink) -> {
            if (profile != null || mode != AuthMode.AUTO || !once.compareAndSet(false, true))
                throw new AssertionError("Unexpected backend or alternate login");
            return (RemoteConnection) Proxy.newProxyInstance(RemoteConnection.class.getClassLoader(),
                    new Class<?>[] {RemoteConnection.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "runBlocking" -> {
                                try {
                                    outcome.set(gate.runBlocking());
                                } catch (IOException | GeneralSecurityException failure) {
                                    throw new AssertionError("Synthetic client failed", failure);
                                }
                            }
                            case "closeWithReason" -> gate.cancel();
                            case "setTargetFps", "setFastColor", "setEncodingMode" -> { }
                            default -> throw new AssertionError("Unexpected transport operation");
                        }
                        return null;
                    });
        });
        try {
            session.start(null, "", "", AuthMode.AUTO, 30, false, null).run();
            return outcome.get();
        } finally {
            session.end(false);
        }
    }

    private record Observed(int acceptedConnections, int logins, int earlyLogins, int otherRequests) { }

    private static final class Peer implements AutoCloseable {
        private final SSLServerSocket listener;
        private final ExecutorService worker = Executors.newSingleThreadExecutor();
        private final Future<Observed> observed;

        Peer(SSLContext context, boolean allowLogin, byte reply, AtomicBoolean verified) throws IOException {
            var loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            listener = (SSLServerSocket) context.getServerSocketFactory().createServerSocket(0, 1, loopback);
            listener.setEnabledProtocols(new String[] {LoopbackCertificates.TLS});
            listener.setSoTimeout(TIMEOUT_MS);
            observed = worker.submit(() -> observe(allowLogin, reply, verified));
        }

        InetSocketAddress endpoint() { return (InetSocketAddress) listener.getLocalSocketAddress(); }

        private Observed observe(boolean allowLogin, byte reply, AtomicBoolean verified) throws IOException {
            SSLSocket accepted;
            try {
                accepted = (SSLSocket) listener.accept();
            } catch (SocketException stopped) {
                if (!listener.isClosed()) throw stopped;
                return new Observed(0, 0, 0, 0);
            }
            try (accepted) {
                accepted.setSoTimeout(TIMEOUT_MS);
                var parameters = accepted.getSSLParameters();
                parameters.setApplicationProtocols(allowLogin ? new String[] {ALLOWED, OTHER} : new String[] {OTHER});
                accepted.setSSLParameters(parameters);
                accepted.startHandshake();
                assertEquals(allowLogin ? ALLOWED : OTHER, accepted.getApplicationProtocol());
                var output = accepted.getOutputStream();
                var input = accepted.getInputStream();
                byte[] request = new byte[1];
                byte[] response = {reply};
                int logins = 0, early = 0, other = 0;
                while (input.read(request) != -1) {
                    if (request[0] == LOGIN) {
                        logins++;
                        if (!verified.get()) early++;
                    } else other++;
                    output.write(response);
                    output.flush();
                }
                return new Observed(1, logins, early, other);
            }
        }

        Observed finish() throws Exception {
            listener.close(); // Also ends accept deterministically in the no-pin case.
            return observed.get(15, TimeUnit.SECONDS);
        }

        @Override public void close() throws Exception {
            try {
                // Do not lose server failures when a client assertion fails before reading the counters.
                finish();
            } finally {
                worker.shutdownNow();
                assertTrue(worker.awaitTermination(15, TimeUnit.SECONDS));
            }
        }
    }

    private static final class Client implements MediaAdmission.Channel {
        private final SSLContext context;
        private final InetSocketAddress target;
        private final AtomicBoolean verified;
        private Socket transport;
        private SSLSocket tls;
        private int attempts, handshakes;
        private Runnable beforeHandshake;

        Client(SSLContext context, InetSocketAddress target, AtomicBoolean verified) {
            this.context = context;
            this.target = target;
            this.verified = verified;
        }

        @Override public PublicKey peerKey() throws IOException {
            attempts++;
            transport = new Socket(java.net.Proxy.NO_PROXY);
            transport.connect(target, TIMEOUT_MS);
            tls = (SSLSocket) context.getSocketFactory().createSocket(transport, "127.0.0.1", target.getPort(), true);
            tls.setEnabledProtocols(new String[] {LoopbackCertificates.TLS});
            tls.setSoTimeout(TIMEOUT_MS);
            var parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            // Synthetic names only. The negotiated mode is covered by this same TLS handshake.
            parameters.setApplicationProtocols(new String[] {ALLOWED, OTHER});
            tls.setSSLParameters(parameters);
            if (beforeHandshake != null) beforeHandshake.run();
            tls.startHandshake();
            assertEquals(LoopbackCertificates.TLS, tls.getSession().getProtocol());
            handshakes++;
            return tls.getSession().getPeerCertificates()[0].getPublicKey();
        }

        @Override public boolean verifyPossession(SessionIdentity owner, PublicKey key) throws IOException {
            // Fresh SSLContext, completed TLS 1.3 handshake, CA validation and IP check above.
            boolean bound = OWNER.equals(owner) && key.equals(tls.getSession().getPeerCertificates()[0].getPublicKey());
            verified.set(bound);
            return bound;
        }

        @Override public boolean approvedLoginAvailable() { return ALLOWED.equals(tls.getApplicationProtocol()); }

        @Override public boolean loginOnce() throws IOException {
            assertTrue("Login before local verification", verified.get());
            tls.getOutputStream().write(new byte[] {LOGIN});
            tls.getOutputStream().flush();
            byte[] response = new byte[1];
            int count = tls.getInputStream().read(response);
            if (count != 1 || (response[0] != ACCEPT && response[0] != REJECT)) throw new IOException("Missing test reply");
            return response[0] == ACCEPT;
        }

        @Override public void close() throws IOException {
            try {
                if (tls != null) tls.close();
            } finally {
                if (transport != null) transport.close();
            }
        }
    }
}
