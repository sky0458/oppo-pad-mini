package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EndpointFamily;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.fixture.LoopbackDesktop;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.*;

public class TcpDialerTest {
    private static final String HOST = "studio.example.ts.net";
    private final InetAddress ipv4 = InetAddress.getByName("100.64.0.8");
    private final InetAddress ipv6 = InetAddress.getByName("fd7a:115c:a1e0::8");
    private final ExecutorService reader = Executors.newSingleThreadExecutor();

    public TcpDialerTest() throws UnknownHostException { }

    @After public void stopReader() {
        reader.shutdownNow();
    }

    @Test public void javaOnlyDeliveryUsesOrdinarySocketEvenInNioMode() throws Exception {
        String previous = System.getProperty("externalvnc.receive");
        System.setProperty("externalvnc.receive", "NIO");
        try (var server = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var dialer = new TcpDialer(null)) {
            try (Socket connection = dialer.connect(server.getInetAddress().getHostAddress(), server.getLocalPort(), false);
                 Socket peer = server.accept()) {
                assertNull(connection.getChannel());
                peer.getOutputStream().write(42);
                assertEquals(42, connection.getInputStream().read());
            }
        } finally {
            if (previous == null) System.clearProperty("externalvnc.receive");
            else System.setProperty("externalvnc.receive", previous);
        }
    }

    @Test public void nativeDeliveryRetainsNioChannel() throws Exception {
        String previous = System.getProperty("externalvnc.receive");
        System.setProperty("externalvnc.receive", "NIO");
        try (var server = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var dialer = new TcpDialer(null)) {
            try (Socket connection = dialer.connect(server.getInetAddress().getHostAddress(), server.getLocalPort(), true);
                 Socket peer = server.accept()) {
                assertNotNull(connection.getChannel());
                peer.getOutputStream().write(43);
                assertEquals(43, connection.getInputStream().read());
            }
        } finally {
            if (previous == null) System.clearProperty("externalvnc.receive");
            else System.setProperty("externalvnc.receive", previous);
        }
    }

    @Test public void channelWriterProgressesWhileReaderHoldsBlockingModeMonitor() throws Exception {
        ExecutorService writer = Executors.newSingleThreadExecutor();
        try (var server = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var channel = java.nio.channels.SocketChannel.open(server.getLocalSocketAddress());
             var peer = server.accept()) {
            Socket connection = channel.socket();
            var progress = new SocketProgress(new SessionMetrics(System::nanoTime), System::nanoTime);
            var output = progress.output(connection);
            CountDownLatch waiting = new CountDownLatch(1);
            peer.setSoTimeout(3000);
            Future<Integer> response = reader.submit(() -> {
                // Model Android's blocking stream read, including the monitor
                // which the legacy channel-backed output adapter also needs.
                synchronized (channel.blockingLock()) {
                    waiting.countDown();
                    return connection.getInputStream().read();
                }
            });
            assertTrue(waiting.await(3, TimeUnit.SECONDS));
            Future<?> sent = writer.submit(() -> {
                output.write(new byte[]{9, 42, 43, 8}, 1, 2);
                output.write(44);
                output.flush();
                return null;
            });
            // The peer deliberately sends no response until all request bytes
            // arrive, reproducing the RFB idle-reader / refresh-writer cycle.
            assertArrayEquals(new byte[]{42, 43, 44}, peer.getInputStream().readNBytes(3));
            sent.get(3, TimeUnit.SECONDS);
            assertFalse(response.isDone());
            peer.getOutputStream().write(45);
            assertEquals(45, response.get(3, TimeUnit.SECONDS).intValue());
            assertEquals(0L, progress.writingSince);
            assertTrue(progress.lastWrite > 0);
        } finally {
            writer.shutdownNow();
        }
    }

    @Test public void prefersIpv6WhenDnsReturnsIpv4First() throws Exception {
        List<InetAddress> attempts = new CopyOnWriteArrayList<>();
        Socket first = new Socket() {
            @Override public void connect(SocketAddress endpoint, int timeout) { }
        };
        try (TcpDialer dialer = dialWith(address -> {
            attempts.add(address);
            return first;
        })) {
            assertSame(first, dialer.connect(HOST, 5900));
            assertEquals(List.of(ipv6), attempts);
            assertFalse(first.isClosed());
        }
        assertTrue(first.isClosed());
    }

    @Test public void fallsBackToIpv4ClosesSlowCandidateAndAuthenticatesOnce() throws Exception {
        WaitingSocket slowIpv6 = new WaitingSocket();
        CountDownLatch connected = new CountDownLatch(1);
        AtomicReference<EndpointFamily> family = new AtomicReference<>();
        AtomicReference<BusinessException> failure = new AtomicReference<>();
        try (LoopbackDesktop server = new LoopbackDesktop(null, "fixture");
             TcpDialer dialer = dialWith(address -> address.equals(ipv6) ? slowIpv6 : new Socket() {
                 @Override public void connect(SocketAddress endpoint, int timeout) throws IOException {
                     super.connect(new InetSocketAddress("127.0.0.1", server.port()), timeout);
                 }
             });
             RfbClient client = new RfbClient(HOST, server.port(), "", "fixture", AuthMode.VNC_PASSWORD,
                     new DesktopEvents() {
                         @Override public void onTcpConnected(EndpointFamily endpoint) { family.set(endpoint); }
                         @Override public void onConnected(String name, int w, int h) { connected.countDown(); }
                         @Override public void onFrame(int w, int h, int[] pixels) { }
                         @Override public void onError(BusinessException error) { failure.set(error); }
                         @Override public void onDisconnected() { }
                         @Override public void onDiagnostic(LogLevel level, String message) { }
                     }, dialer)) {
            Future<?> run = reader.submit(client::runBlocking);
            assertTrue(slowIpv6.connecting.await(5, TimeUnit.SECONDS));
            assertTrue(connected.await(5, TimeUnit.SECONDS));
            assertEquals(EndpointFamily.IPV4, family.get());
            assertTrue(slowIpv6.isClosed());
            assertEquals(1, server.authentications.get());
            client.close();
            run.get(5, TimeUnit.SECONDS);
            assertNull(failure.get());
        }
    }

    @Test public void cancelClosesBothPendingSocketsAndUnblocksReader() throws Exception {
        WaitingSocket first = new WaitingSocket(), second = new WaitingSocket();
        try (TcpDialer dialer = dialWith(address -> address.equals(ipv6) ? first : second)) {
            Future<Socket> attempt = reader.submit(() -> dialer.connect(HOST, 5900));
            assertTrue(first.connecting.await(5, TimeUnit.SECONDS));
            assertTrue(second.connecting.await(5, TimeUnit.SECONDS));
            dialer.close();
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> attempt.get(1, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof SocketException);
            assertTrue(first.isClosed());
            assertTrue(second.isClosed());
        }
    }

    @Test public void refusedTailnetPortsReportTcpFailureWithOriginalCause() {
        ConnectException refused = new ConnectException("Fixture port refused");
        try (TcpDialer dialer = dialWith(address -> new Socket() {
            @Override public void connect(SocketAddress endpoint, int timeout) throws IOException {
                throw refused;
            }
        })) {
            BusinessException failure = assertThrows(BusinessException.class, () -> dialer.connect(HOST, 5900));
            assertEquals(BusinessException.Code.TAILNET_TCP_FAILED, failure.code());
            assertSame(refused, failure.getCause());
        }
    }

    @Test public void cancellingDuringDnsDoesNotOpenAnySockets() throws Exception {
        CountDownLatch resolving = new CountDownLatch(1), resolveReleased = new CountDownLatch(1);
        try (TcpDialer dialer = new TcpDialer(new TcpDialer.NetworkAccess() {
            @Override public InetAddress[] resolve(String host) {
                resolving.countDown();
                try { resolveReleased.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                return new InetAddress[]{ipv6, ipv4};
            }

            @Override public Socket openSocket(InetAddress address) {
                throw new AssertionError("Dialed after DNS was cancelled");
            }
        })) {
            Future<Socket> attempt = reader.submit(() -> dialer.connect(HOST, 5900));
            assertTrue(resolving.await(5, TimeUnit.SECONDS));
            dialer.close();
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> attempt.get(1, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof SocketException);
        } finally {
            resolveReleased.countDown();
        }
    }

    private TcpDialer dialWith(Function<InetAddress, Socket> open) {
        return new TcpDialer(new TcpDialer.NetworkAccess() {
            @Override public InetAddress[] resolve(String host) { return new InetAddress[]{ipv4, ipv6}; }
            @Override public Socket openSocket(InetAddress address) { return open.apply(address); }
        });
    }

    private static final class WaitingSocket extends Socket {
        final CountDownLatch connecting = new CountDownLatch(1);
        private final CountDownLatch closed = new CountDownLatch(1);

        @Override public void connect(SocketAddress endpoint, int timeout) throws IOException {
            connecting.countDown();
            try { closed.await(timeout, TimeUnit.MILLISECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            throw new SocketException("Test connection ended");
        }

        @Override public synchronized void close() throws IOException {
            super.close();
            closed.countDown();
        }
    }
}
