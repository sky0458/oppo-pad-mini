package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.TailnetAddresses;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.channels.SocketChannel;
import java.util.function.BooleanSupplier;
import io.github.externalvnc.repo.manager.rfb.codec.WireInput;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Owns all sockets from the start of a single dial through closing the selected socket. */
final class TcpDialer implements AutoCloseable {
    interface NetworkAccess {
        InetAddress[] resolve(String host) throws IOException;
        Socket openSocket(InetAddress address) throws IOException;
    }

    /** Platform adapter may borrow a duplicated descriptor, never replace VPN routing. */
    interface DirectReceive extends WireInput.DirectReader, AutoCloseable {
        @Override void close() throws IOException;
    }
    interface SocketAccess {
        DirectReceive open(Socket socket, BooleanSupplier active);
        String diagnostics(Socket socket);
    }

    private static final int TIMEOUT_MS = 8000;
    private static final int MAX_PARALLEL = 4;
    private static final long STAGGER_NS = TimeUnit.MILLISECONDS.toNanos(250);
    // Some platform DNS calls ignore interruption. The shared pool bounds leftover resolver work.
    private static final ThreadPoolExecutor DNS = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(8), task -> {
                Thread thread = new Thread(task, "vnc-dns");
                thread.setDaemon(true);
                return thread;
            });
    static { DNS.allowCoreThreadTimeOut(true); }
    private static final Result CANCELLED = new Result(null, null);
    private final NetworkAccess network;
    private final SocketAccess socketAccess;
    private final Set<Socket> sockets = new HashSet<>();
    private final ExecutorService workers;
    private final BlockingQueue<Result> results = new LinkedBlockingQueue<>();
    private Future<InetAddress[]> resolver;
    private boolean stopped;
    // Set once before submitting any dial workers; the connection is single-use.
    private boolean directPayload = true;

    private record Result(Socket socket, Exception failure) { }

    TcpDialer(NetworkAccess network) { this(network, null); }

    TcpDialer(NetworkAccess network, SocketAccess socketAccess) {
        this.network = network;
        this.socketAccess = socketAccess;
        workers = Executors.newFixedThreadPool(MAX_PARALLEL, task -> {
            Thread thread = new Thread(task, "vnc-dial");
            thread.setDaemon(true);
            return thread;
        });
    }

    DirectReceive nativeReceive(Socket socket, BooleanSupplier active) {
        return socketAccess == null ? null : socketAccess.open(socket, active);
    }

    String socketDiagnostics(Socket socket) {
        return socketAccess == null || socket == null ? "tcpInfo=unavailable" : socketAccess.diagnostics(socket);
    }

    Socket connect(String host, int port) throws IOException {
        return connect(host, port, true);
    }

    Socket connect(String host, int port, boolean direct) throws IOException {
        directPayload = direct;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        Socket winner = null;
        try {
            List<InetAddress> addresses = interleave(resolve(host, deadline));
            winner = race(addresses, port, deadline);
            return winner;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            InterruptedIOException error = new InterruptedIOException("Dial interrupted");
            error.initCause(interrupted);
            throw error;
        } finally {
            stop(winner);
        }
    }

    @SuppressWarnings("PMD.PreserveStackTrace") // Intentionally unwraps Future ExecutionException to its real cause.
    private InetAddress[] resolve(String host, long deadline) throws IOException, InterruptedException {
        Future<InetAddress[]> pending;
        synchronized (this) {
            if (stopped) throw new SocketException("Dial closed");
            try {
                resolver = DNS.submit(() -> network == null ? InetAddress.getAllByName(host) : network.resolve(host));
            } catch (RejectedExecutionException busy) {
                throw new BusinessException(dialFailure(), busy);
            }
            pending = resolver;
        }
        try {
            return pending.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (CancellationException cancelled) {
            SocketException error = new SocketException("Dial closed");
            error.initCause(cancelled);
            throw error;
        } catch (TimeoutException timeout) {
            Code code = network != null && TailnetAddresses.isMagicDnsName(host) ? Code.TAILNET_DNS_FAILED : Code.CONNECTION_FAILED;
            throw new BusinessException(code, timeout);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof IOException io) throw io;
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new IOException(cause != null ? cause : failed);
        }
    }

    private static List<InetAddress> interleave(InetAddress[] addresses) {
        List<InetAddress> ipv6 = new ArrayList<>(), ipv4 = new ArrayList<>();
        for (InetAddress address : new LinkedHashSet<>(Arrays.asList(addresses))) {
            (address instanceof Inet6Address ? ipv6 : ipv4).add(address);
        }
        List<InetAddress> ordered = new ArrayList<>();
        for (int i = 0; i < Math.max(ipv6.size(), ipv4.size()); i++) {
            if (i < ipv6.size()) ordered.add(ipv6.get(i));
            if (i < ipv4.size()) ordered.add(ipv4.get(i));
        }
        return ordered;
    }

    private Socket race(List<InetAddress> addresses, int port, long deadline)
            throws IOException, InterruptedException {
        int next = 0;
        int pending = 0;
        long nextStart = System.nanoTime();
        Exception lastFailure = null;
        while (pending > 0 || next < addresses.size()) {
            long now = System.nanoTime();
            if (now >= deadline)
                throw new BusinessException(dialFailure(), new SocketTimeoutException("TCP dial timed out"));
            if (pending < MAX_PARALLEL && next < addresses.size() && now >= nextStart) {
                start(addresses.get(next++), port, deadline);
                pending++;
                nextStart = now + STAGGER_NS;
            }
            long wakeAt = pending < MAX_PARALLEL && next < addresses.size()
                    ? Math.min(deadline, nextStart) : deadline;
            Result result = results.poll(wakeAt - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (result == null) continue;
            if (result == CANCELLED) throw new SocketException("Dial closed");
            if (result.socket != null) return result.socket;
            pending--;
            lastFailure = result.failure;
            nextStart = System.nanoTime();
        }
        if (lastFailure instanceof RuntimeException runtime) throw runtime;
        throw new BusinessException(dialFailure(), lastFailure);
    }

    private Code dialFailure() { return network == null ? Code.CONNECTION_FAILED : Code.TAILNET_TCP_FAILED; }

    private synchronized void start(InetAddress address, int port, long deadline) throws SocketException {
        if (stopped) throw new SocketException("Dial closed");
        workers.execute(() -> {
            Socket socket = null;
            try {
                socket = track(network == null ? openDirectSocket() : network.openSocket(address));
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new SocketTimeoutException("TCP dial timed out");
                int timeout = Math.max(1, (int) TimeUnit.NANOSECONDS.toMillis(remaining));
                socket.connect(new InetSocketAddress(address, port), timeout);
                if (!results.offer(new Result(socket, null))) {
                    discard(socket);
                }
            } catch (IOException | RuntimeException failed) {
                discard(socket);
                if (!results.offer(new Result(null, failed))) {
                    // Queue is unbounded; failure only occurs if interrupted or shut down.
                }
            }
        });
    }

    private Socket openDirectSocket() {
        if (!directPayload) return new Socket();
        // No hidden FD reflection or duplicate owner. A bound VPN factory remains
        // authoritative for Tailnet sockets; never substitute an unbound channel.
        if (!"NIO".equals(System.getProperty("externalvnc.receive", "NIO"))) return new Socket();
        try { return SocketChannel.open().socket(); }
        catch (IOException | UnsupportedOperationException unavailable) { return new Socket(); }
    }

    private synchronized Socket track(Socket socket) throws SocketException {
        if (stopped) {
            closeSocket(socket);
            throw new SocketException("Dial closed");
        }
        sockets.add(socket);
        return socket;
    }

    private synchronized void discard(Socket socket) {
        if (sockets.remove(socket)) closeSocket(socket);
    }

    private synchronized void stop(Socket keep) {
        stopped = true;
        if (resolver != null) {
            resolver.cancel(true);
            DNS.remove((Runnable) resolver);
            resolver = null;
        }
        for (Socket socket : sockets) {
            if (socket != keep) closeSocket(socket);
        }
        sockets.clear();
        if (keep != null && !keep.isClosed()) sockets.add(keep);
        workers.shutdownNow();
    }

    @Override public synchronized void close() {
        stop(null);
        boolean queued = results.offer(CANCELLED);
        if (!queued) {
            results.clear();
            results.add(CANCELLED);
        }
    }

    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }
}
