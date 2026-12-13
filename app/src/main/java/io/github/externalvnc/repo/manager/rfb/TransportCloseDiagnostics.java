package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.TransportClose;
import io.github.externalvnc.common.TransportCloseReason;
import java.io.EOFException;
import java.net.SocketTimeoutException;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class TransportCloseDiagnostics {
    // Exact messages only. The immutable dictionary avoids a growing control-flow tree
    // and never returns arbitrary exception text.
    private static final Map<String, String> MESSAGE_CATEGORIES = messageCategories();

    private static Map<String, String> messageCategories() {
        Map<String, String> categories = new HashMap<>(48);
        categories.put("socket closed", "SOCKET_CLOSED");
        categories.put("socket is closed", "SOCKET_CLOSED");
        categories.put("connection reset", "CONNECTION_RESET");
        categories.put("connection reset by peer", "CONNECTION_RESET");
        categories.put("read failed: econnreset (connection reset by peer)", "CONNECTION_RESET");
        categories.put("recvfrom failed: econnreset (connection reset by peer)", "CONNECTION_RESET");
        categories.put("native receive: econnreset", "CONNECTION_RESET");
        categories.put("broken pipe", "BROKEN_PIPE");
        categories.put("write failed: epipe (broken pipe)", "BROKEN_PIPE");
        categories.put("recvfrom failed: epipe (broken pipe)", "BROKEN_PIPE");
        categories.put("native receive: epipe", "BROKEN_PIPE");
        categories.put("software caused connection abort", "CONNECTION_ABORTED");
        categories.put("read failed: econnaborted (software caused connection abort)", "CONNECTION_ABORTED");
        categories.put("recvfrom failed: econnaborted (software caused connection abort)", "CONNECTION_ABORTED");
        categories.put("native receive: econnaborted", "CONNECTION_ABORTED");
        categories.put("connection timed out", "TIMEOUT");
        categories.put("read failed: etimedout (connection timed out)", "TIMEOUT");
        categories.put("recvfrom failed: etimedout (connection timed out)", "TIMEOUT");
        categories.put("native receive: etimedout", "TIMEOUT");
        categories.put("network is unreachable", "NETWORK_UNREACHABLE");
        categories.put("read failed: enetunreach (network is unreachable)", "NETWORK_UNREACHABLE");
        categories.put("recvfrom failed: enetunreach (network is unreachable)", "NETWORK_UNREACHABLE");
        categories.put("native receive: enetunreach", "NETWORK_UNREACHABLE");
        categories.put("native receive: ehostunreach", "HOST_UNREACHABLE");
        categories.put("native receive: enotconn", "NOT_CONNECTED");
        categories.put("native receive: eperm", "NETWORK_RESTRICTED");
        categories.put("native receive: enetdown", "NETWORK_DOWN");
        categories.put("native receive cancelled", "NATIVE_CANCELLED");
        categories.put("native socket receive failed", "NATIVE_IO");
        return Collections.unmodifiableMap(categories);
    }

    private TransportCloseDiagnostics() { }

    static TransportCloseReason protocolFailure(BusinessException failure) {
        return switch (failure.code()) {
            case AUTH_REQUIRED, AUTH_UNSUPPORTED, AUTH_REJECTED -> TransportCloseReason.AUTHENTICATION;
            case PROTOCOL_ERROR -> TransportCloseReason.PROTOCOL;
            default -> TransportCloseReason.UNKNOWN;
        };
    }

    static void record(DesktopEvents listener, SocketProgress progress, BusinessException failure,
                       TransportCloseReason reason, TransportCloseReason requested) {
        long now = System.nanoTime();
        Throwable cause = failure == null ? null : failure.getCause();
        listener.onTransportClose(new TransportClose(reason, requested, failure == null ? null : failure.code(),
                cause == null ? "NONE" : cause.getClass().getSimpleName(), detail(cause),
                age(now, progress.lastRead), age(now, progress.lastWrite)));
    }

    private static long age(long nowNs, long sampleNs) {
        return sampleNs == 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(Math.max(0, nowNs - sampleNs));
    }

    private static String detail(Throwable cause) {
        if (cause == null) return "NONE";
        // On Android a native socket failure can surface as a generic IOException.
        // Inspect only a bounded cause chain and emit fixed tokens, never raw text.
        for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
            String category = category(cause);
            if (!"UNKNOWN".equals(category)) return category;
        }
        return "UNKNOWN";
    }

    private static String category(Throwable cause) {
        if (cause instanceof EOFException) return "END_OF_STREAM";
        if (cause instanceof SocketTimeoutException) return "TIMEOUT";
        if (cause instanceof ClosedByInterruptException) return "CHANNEL_INTERRUPTED";
        if (cause instanceof AsynchronousCloseException) return "CHANNEL_ASYNC_CLOSED";
        if (cause instanceof ClosedChannelException) return "CHANNEL_CLOSED";
        String message = cause.getMessage();
        return message == null ? "UNKNOWN" : MESSAGE_CATEGORIES.getOrDefault(
                message.toLowerCase(Locale.ROOT), "UNKNOWN");
    }
}
